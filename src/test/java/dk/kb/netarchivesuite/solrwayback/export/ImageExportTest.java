package dk.kb.netarchivesuite.solrwayback.export;

import dk.kb.netarchivesuite.solrwayback.UnitTestUtils;
import dk.kb.netarchivesuite.solrwayback.facade.Facade;
import dk.kb.netarchivesuite.solrwayback.properties.PropertiesLoader;
import dk.kb.netarchivesuite.solrwayback.properties.PropertiesLoaderWeb;
import dk.kb.netarchivesuite.solrwayback.service.SolrWaybackResource;
import dk.kb.netarchivesuite.solrwayback.service.exception.InvalidArgumentServiceException;
import dk.kb.netarchivesuite.solrwayback.solr.NetarchiveSolrTestClient;
import dk.kb.netarchivesuite.solrwayback.solr.SolrStreamDirect;
import dk.kb.netarchivesuite.solrwayback.util.DateUtils;
import dk.kb.netarchivesuite.solrwayback.normalise.Normalisation;
import org.apache.commons.io.IOUtils;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;
import org.apache.solr.common.SolrInputDocument;
import org.apache.solr.core.CoreContainer;
import org.apache.solr.core.NodeConfig;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Tests export of image search results, using real image records from a WARC and an embedded Solr.
 */
public class ImageExportTest {
    private static final String SOLR_HOME = "target/test-classes/solr_9";
    private static final String DIRECT = "http://www.archive.org/images/logoc.jpg";
    private static final String LINKED = "http://www.archive.org/images/hewlett.jpg";
    private static final String UNRELATED = "http://www.archive.org/images/star.png";

    private static CoreContainer coreContainer;
    private static EmbeddedSolrServer solr;
    private static String warc;

    private final long originalWarcMax = PropertiesLoaderWeb.EXPORT_WARC_MAXRESULTS;
    private final long originalZipMax = PropertiesLoaderWeb.EXPORT_ZIP_MAXRESULTS;

    @BeforeClass
    public static void setUp() throws Exception {
        PropertiesLoader.initProperties(UnitTestUtils.getFile("properties/solrwayback_unittest.properties").getPath());
        PropertiesLoaderWeb.initProperties(UnitTestUtils.getFile("properties/solrwaybackweb_unittest.properties").getPath());
        warc = UnitTestUtils.getFile("example_warc/IAH-20080430204825-00000-blackbook.warc").getCanonicalPath();

        // Embedded Solr 9.1+ must have absolute home both as env and explicit param
        Path solrHome = Path.of(SOLR_HOME).toAbsolutePath();
        System.setProperty("solr.install.dir", solrHome.toString());
        coreContainer = new CoreContainer(new NodeConfig.NodeConfigBuilder("netarchivebuilder", solrHome).build());
        coreContainer.load();
        solr = new EmbeddedSolrServer(coreContainer, "netarchivebuilder");
        NetarchiveSolrTestClient.initializeOverLoadUnitTest(solr);
        SolrStreamDirect.setDefaultSolrClient(solr);

        solr.deleteByQuery("*:*");
        // Matches the query itself
        addImage("direct", "kittens", DIRECT, "jpg", 49171);
        // Does not match the query, but is linked from a webpage that does
        addImage("linked", "other", LINKED, "jpg", 181688);
        // Neither matches the query nor is linked from a matching page
        addImage("unrelated", "other", UNRELATED, "png", 55347);

        // The webpage itself must not be part of the export. The offset is invalid to make that fail visibly
        SolrInputDocument page = createDoc("page", "kittens", "http://www.archive.org/", 1);
        page.addField("content_type_norm", "html");
        page.addField("content_type", "text/html");
        page.addField("links_images", Collections.singletonList(LINKED));
        solr.add(page);
        solr.commit();
    }

    @AfterClass
    public static void tearDown() throws Exception {
        solr.deleteByQuery("*:*");
        solr.commit();
        coreContainer.shutdown();
        solr.close();
    }

    @After
    public void restoreProperties() {
        PropertiesLoaderWeb.EXPORT_WARC_MAXRESULTS = originalWarcMax;
        PropertiesLoaderWeb.EXPORT_ZIP_MAXRESULTS = originalZipMax;
        PropertiesLoaderWeb.ALLOW_EXPORT_WARC = true;
        PropertiesLoaderWeb.ALLOW_EXPORT_ZIP = true;
    }

    /** The WARC holds images matching the query and images linked from matching webpages, but nothing else. */
    @Test
    public void warcContainsDirectAndLinkedImages() throws Exception {
        try (InputStream is = Facade.exportImages(true, false, "title:kittens")) {
            assertEquals(Set.of(DIRECT, LINKED), getWarcURLs(is));
        }
    }

    /** With gzip enabled, the WARC is gzipped and holds the same images. */
    @Test
    public void gzippedWarc() throws Exception {
        try (InputStream is = new GZIPInputStream(Facade.exportImages(true, true, "title:kittens"))) {
            assertEquals(Set.of(DIRECT, LINKED), getWarcURLs(is));
        }
    }

    /** The ZIP holds the same images as the WARC, with correct file extensions and sizes. */
    @Test
    public void zipContainsDirectAndLinkedImages() throws Exception {
        Map<String, Integer> files = exportZip();
        assertEquals("Unexpected files: " + files, 2, files.size());
        for (Map.Entry<String, Integer> file : files.entrySet()) {
            assertTrue("Should have the image extension: " + file, file.getKey().endsWith(".jpg"));
            int expectedSize = file.getKey().startsWith("direct") ? 1662 : 7510;
            assertEquals("Size of " + file.getKey(), expectedSize, file.getValue().intValue());
        }
    }

    /** WARC and ZIP exports stop at their configured maximum number of images. */
    @Test
    public void exportsStopAtConfiguredLimit() throws Exception {
        PropertiesLoaderWeb.EXPORT_WARC_MAXRESULTS = 1;
        PropertiesLoaderWeb.EXPORT_ZIP_MAXRESULTS = 1;
        try (InputStream is = Facade.exportImages(true, false, "title:kittens")) {
            assertEquals(1, getWarcURLs(is).size());
        }
        assertEquals(1, exportZip().size());
    }

    /** The endpoints reject missing queries and exports that are disabled in the configuration. */
    @Test
    public void endpointsRespectConfigurationAndRequireQuery() {
        SolrWaybackResource resource = new SolrWaybackResource();
        assertThrows(InvalidArgumentServiceException.class,
                     () -> resource.exportImages("", false, Collections.emptyList()));
        assertThrows(InvalidArgumentServiceException.class,
                     () -> resource.exportImagesZip(null, Collections.emptyList()));

        PropertiesLoaderWeb.ALLOW_EXPORT_WARC = false;
        PropertiesLoaderWeb.ALLOW_EXPORT_ZIP = false;
        assertThrows(InvalidArgumentServiceException.class,
                     () -> resource.exportImages("title:kittens", false, Collections.emptyList()));
        assertThrows(InvalidArgumentServiceException.class,
                     () -> resource.exportImagesZip("title:kittens", Collections.emptyList()));
    }

    /** @return the names and sizes of the files in the exported zip. */
    private static Map<String, Integer> exportZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Facade.exportImagesZip(true, "title:kittens").write(out);

        Map<String, Integer> files = new TreeMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                files.put(entry.getName(), IOUtils.toByteArray(zip).length);
            }
        }
        return files;
    }

    private static Set<String> getWarcURLs(InputStream warcStream) throws IOException {
        String content = IOUtils.toString(warcStream, StandardCharsets.ISO_8859_1);
        Matcher matcher = Pattern.compile("WARC-Target-URI: (\\S+)").matcher(content);
        Set<String> urls = new TreeSet<>();
        while (matcher.find()) {
            urls.add(matcher.group(1));
        }
        return urls;
    }

    private static void addImage(String id, String title, String url, String extension, long offset) throws Exception {
        SolrInputDocument image = createDoc(id, title, url, offset);
        image.addField("content_type_norm", "image");
        image.addField("content_type", "image/" + extension);
        image.addField("content_type_ext", extension);
        image.addField("image_size", 10000);
        solr.add(image);
    }

    private static SolrInputDocument createDoc(String id, String title, String url, long offset) throws Exception {
        SolrInputDocument doc = new SolrInputDocument();
        doc.addField("id", id);
        doc.addField("title", title);
        doc.addField("url", url);
        doc.addField("url_norm", Normalisation.canonicaliseURL(url));
        doc.addField("hash", "sha1:" + id);
        doc.addField("record_type", "response");
        doc.addField("source_file_path", warc);
        doc.addField("source_file_offset", offset);
        doc.addField("crawl_date", DateUtils.solrTimestampToJavaDate("2008-04-30T20:48:25Z"));
        return doc;
    }
}
