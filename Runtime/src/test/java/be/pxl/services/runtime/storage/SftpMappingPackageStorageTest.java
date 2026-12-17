package be.pxl.services.runtime.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.integration.file.remote.SessionCallback;
import org.springframework.integration.file.remote.session.Session;
import org.springframework.integration.sftp.session.SftpRemoteFileTemplate;
import tools.jackson.databind.ObjectMapper;

import be.pxl.services.runtime.config.SharedSftpProperties;
import be.pxl.services.runtime.domain.ActiveMappingPackage;
import be.pxl.services.runtime.exception.InvalidMappingPackageException;
import be.pxl.services.runtime.exception.MappingPackageNotFoundException;
import be.pxl.services.runtime.exception.SharedStorageException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SftpMappingPackageStorageTest {

    private static final String ROOT = "/Packages";

    private SftpRemoteFileTemplate template;
    private Session<SftpClient.DirEntry> session;
    private MutableClock clock;
    private SftpMappingPackageStorage storage;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() throws Exception {
        template = mock(SftpRemoteFileTemplate.class);
        session = mock(Session.class);
        clock = new MutableClock(Instant.parse("2026-11-27T12:00:00Z"));
        // The storage does all reads in one session; by default nothing exists on the mocked SFTP
        when(template.execute(any())).thenAnswer(invocation -> {
            SessionCallback<SftpClient.DirEntry, Object> callback = invocation.getArgument(0);
            return callback.doInSession(session);
        });
        when(session.finalizeRaw()).thenReturn(true);
        SharedSftpProperties properties = new SharedSftpProperties(
                "localhost", 22, "shareduser", "", null, ROOT, true, 0, 0, SharedSftpProperties.DEFAULT_CACHE_TTL_MS);
        storage = new SftpMappingPackageStorage(template, properties, new ObjectMapper(), clock);
    }

    @Test
    @DisplayName("TC-52-01 a known customer gets the package that is active in active.json, with status ACTIVE")
    void getActivePackageReturnsVersionFromActiveJson() {
        folder(ROOT, "nouryon");
        folder(ROOT + "/nouryon", "v1", "v2");
        folder(ROOT + "/nouryon/v1", "inbound");
        folder(ROOT + "/nouryon/v2", "inbound");
        packageFolder(ROOT + "/nouryon/v1/inbound", "v1");
        packageFolder(ROOT + "/nouryon/v2/inbound", "v2");
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v2", "updated_at": "2026-11-20T10:00:00Z", "updated_by": "lead_analyst" } }
                """);

        ActiveMappingPackage result = storage.getActivePackage("nouryon", "inbound");

        assertEquals("nouryon", result.customer());
        assertEquals("inbound", result.packageType());
        assertEquals("v2", result.version());
        assertEquals(ActiveMappingPackage.STATUS_ACTIVE, result.status());
        assertEquals("2026-11-20T10:00:00Z", result.activatedAt());
        assertEquals("lead_analyst", result.activatedBy());
        assertEquals("v2", result.mappingPackage().path("meta").path("package_version").asString());
        assertTrue(result.mappingPackage().path("mappings").isArray());
    }

    @Test
    @DisplayName("TC-52-02 only the active version is returned, not an older or newer version")
    void getActivePackageReturnsOnlyActiveVersion() {
        nouryonWithThreeVersions();
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v2" } }
                """);

        ActiveMappingPackage result = storage.getActivePackage("nouryon", "inbound");

        assertEquals("v2", result.version());
        assertEquals("v2", result.mappingPackage().path("meta").path("package_version").asString());
    }

    @Test
    @DisplayName("Without active.json the newest version is active, like on the Version Control page")
    void getActivePackageWithoutActiveJsonReturnsNewestVersion() {
        nouryonWithThreeVersions();

        ActiveMappingPackage result = storage.getActivePackage("nouryon", "inbound");

        assertEquals("v3", result.version());
        // No active.json: date and user come from the meta block of MPackage.json
        assertEquals("2024-06-19T12:00:00Z", result.activatedAt());
        assertEquals("analist_a", result.activatedBy());
    }

    @Test
    @DisplayName("active.json pointing to a version that does not exist falls back to the newest version")
    void getActivePackageWithMissingActiveVersionReturnsNewestVersion() {
        nouryonWithThreeVersions();
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v9" } }
                """);

        assertEquals("v3", storage.getActivePackage("nouryon", "inbound").version());
    }

    @Test
    @DisplayName("A broken active.json is ignored and the newest version is used")
    void getActivePackageWithBrokenActiveJsonReturnsNewestVersion() {
        nouryonWithThreeVersions();
        file(ROOT + "/nouryon/active.json", "not json");

        assertEquals("v3", storage.getActivePackage("nouryon", "inbound").version());
    }

    @Test
    @DisplayName("v10 is newer than v9 (versions are compared as numbers, not as text)")
    void getActivePackageComparesVersionsAsNumbers() {
        folder(ROOT, "nouryon");
        folder(ROOT + "/nouryon", "v9", "v10");
        folder(ROOT + "/nouryon/v9", "inbound");
        folder(ROOT + "/nouryon/v10", "inbound");
        packageFolder(ROOT + "/nouryon/v9/inbound", "v9");
        packageFolder(ROOT + "/nouryon/v10/inbound", "v10");

        assertEquals("v10", storage.getActivePackage("nouryon", "inbound").version());
    }

    @Test
    @DisplayName("Customer and type are found regardless of upper/lower case")
    void getActivePackageIgnoresCase() {
        nouryonWithThreeVersions();

        ActiveMappingPackage result = storage.getActivePackage("Nouryon", "INBOUND");

        assertEquals("nouryon", result.customer());
        assertEquals("inbound", result.packageType());
    }

    @Test
    @DisplayName("An outbound package is not returned when inbound is asked")
    void getActivePackageForOtherTypeThrowsNotFound() {
        folder(ROOT, "nouryon");
        folder(ROOT + "/nouryon", "v1");
        folder(ROOT + "/nouryon/v1", "outbound");
        packageFolder(ROOT + "/nouryon/v1/outbound", "v1");

        assertThrows(MappingPackageNotFoundException.class, () -> storage.getActivePackage("nouryon", "inbound"));
    }

    @Test
    @DisplayName("An unknown customer gives MappingPackageNotFoundException")
    void getActivePackageForUnknownCustomerThrowsNotFound() {
        folder(ROOT, "nouryon");

        assertThrows(MappingPackageNotFoundException.class,
                () -> storage.getActivePackage("onbekendeklant123", "inbound"));
    }

    @Test
    @DisplayName("A path in the customer or type is refused, so no other folder can be read")
    void getActivePackageRefusesPathTraversal() {
        assertThrows(IllegalArgumentException.class, () -> storage.getActivePackage("../secret", "inbound"));
        assertThrows(IllegalArgumentException.class, () -> storage.getActivePackage("nouryon", "in/bound"));
    }

    @Test
    @DisplayName("An empty customer or type gives IllegalArgumentException")
    void getActivePackageRefusesEmptyParameters() {
        assertThrows(IllegalArgumentException.class, () -> storage.getActivePackage(" ", "inbound"));
        assertThrows(IllegalArgumentException.class, () -> storage.getActivePackage("nouryon", null));
    }

    @Test
    @DisplayName("A broken or non-object MPackage.json throws InvalidMappingPackageException")
    void getActivePackageWithBrokenPackageJsonThrowsInvalidMappingPackageException() throws Exception {
        folder(ROOT, "nouryon");
        folder(ROOT + "/nouryon", "v1");
        folder(ROOT + "/nouryon/v1", "inbound");
        when(session.exists(ROOT + "/nouryon/v1/inbound")).thenReturn(true);
        when(session.list(ROOT + "/nouryon/v1/inbound")).thenReturn(new SftpClient.DirEntry[] {fileEntry("MPackage.json")});
        file(ROOT + "/nouryon/v1/inbound/MPackage.json", "{ not json");

        InvalidMappingPackageException parseEx = assertThrows(
                InvalidMappingPackageException.class, () -> storage.getActivePackage("nouryon", "inbound"));
        assertEquals("MPackage.json is not valid JSON", parseEx.getMessage());

        file(ROOT + "/nouryon/v1/inbound/MPackage.json", "[1, 2, 3]");
        InvalidMappingPackageException arrayEx = assertThrows(
                InvalidMappingPackageException.class, () -> storage.getActivePackage("nouryon", "inbound"));
        assertEquals("MPackage.json is not a JSON object", arrayEx.getMessage());
    }

    @Test
    @DisplayName("An SFTP server that cannot be reached gives SharedStorageException")
    void getActivePackageWithSftpDownThrowsStorageException() throws Exception {
        when(session.readRaw(anyString())).thenThrow(new IOException("Connection refused"));

        assertThrows(SharedStorageException.class, () -> storage.getActivePackage("nouryon", "inbound"));
    }

    @Test
    @DisplayName("Direct fast-path resolves active.json + MPackage.json in 2 reads with zero directory listings")
    void getActivePackageUsesDirectFastPathWithoutDirectoryListings() throws Exception {
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v2", "updated_at": "2026-11-20T10:00:00Z", "updated_by": "lead_analyst" } }
                """);
        file(ROOT + "/nouryon/v2/inbound/MPackage.json", """
                { "meta": { "package_version": "v2" }, "mappings": [] }
                """);

        ActiveMappingPackage result = storage.getActivePackage("nouryon", "inbound");

        assertEquals("v2", result.version());
        verify(session, never()).list(anyString());
        verify(session, never()).exists(anyString());
    }

    @Test
    @DisplayName("Resolved active mapping package is cached until TTL expires, then reloaded from SFTP")
    void getActivePackageCachesWithinTtlAndRefreshesAfterExpiry() {
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v2" } }
                """);
        file(ROOT + "/nouryon/v2/inbound/MPackage.json", """
                { "meta": { "package_version": "v2" }, "mappings": [] }
                """);
        file(ROOT + "/nouryon/v3/inbound/MPackage.json", """
                { "meta": { "package_version": "v3" }, "mappings": [] }
                """);

        assertEquals("v2", storage.getActivePackage("nouryon", "inbound").version());
        // Second call (even with different case) hits the in-memory cache without touching SFTP
        assertEquals("v2", storage.getActivePackage("Nouryon", "INBOUND").version());
        verify(template, times(1)).execute(any());

        // Switch active version on SFTP and advance clock past default 30s TTL
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v3" } }
                """);
        clock.advance(Duration.ofSeconds(31));

        assertEquals("v3", storage.getActivePackage("nouryon", "inbound").version());
        verify(template, times(2)).execute(any());
    }

    @Test
    @DisplayName("Caching can be disabled with cacheTtlMs=0 and errors are never cached")
    void cacheDisabledAndNegativeResultsNotCached() {
        SharedSftpProperties noCacheProps = new SharedSftpProperties(
                "localhost", 22, "shareduser", "", null, ROOT, true, 0, 0, 0L);
        SftpMappingPackageStorage uncached = new SftpMappingPackageStorage(template, noCacheProps, new ObjectMapper(), clock);
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v1" } }
                """);
        file(ROOT + "/nouryon/v1/inbound/MPackage.json", """
                { "meta": { "package_version": "v1" }, "mappings": [] }
                """);

        assertEquals("v1", uncached.getActivePackage("nouryon", "inbound").version());
        assertEquals("v1", uncached.getActivePackage("nouryon", "inbound").version());
        verify(template, times(2)).execute(any());

        // Missing package must never be cached in the cached storage instance
        assertThrows(MappingPackageNotFoundException.class, () -> storage.getActivePackage("acme", "inbound"));
        file(ROOT + "/acme/active.json", """
                { "inbound": { "version": "v1" } }
                """);
        file(ROOT + "/acme/v1/inbound/MPackage.json", """
                { "meta": { "package_version": "v1" }, "mappings": [] }
                """);
        assertEquals("v1", storage.getActivePackage("acme", "inbound").version());
    }

    @Test
    @DisplayName("Single-flight coalescing ensures concurrent workers on a cold cache perform only one SFTP fetch")
    void concurrentColdCacheMissesShareSingleSftpFetch() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicInteger sftpCalls = new AtomicInteger();

        doAnswer(invocation -> {
            sftpCalls.incrementAndGet();
            fetchStarted.countDown();
            releaseFetch.await(5, TimeUnit.SECONDS);
            SessionCallback<SftpClient.DirEntry, Object> callback = invocation.getArgument(0);
            return callback.doInSession(session);
        }).when(template).execute(any());
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "v2" } }
                """);
        file(ROOT + "/nouryon/v2/inbound/MPackage.json", """
                { "meta": { "package_version": "v2" }, "mappings": [] }
                """);

        int callers = 8;
        CountDownLatch allCallersReady = new CountDownLatch(callers);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<ActiveMappingPackage>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    allCallersReady.countDown();
                    allCallersReady.await(5, TimeUnit.SECONDS);
                    return storage.getActivePackage("nouryon", "inbound");
                }));
            }
            assertTrue(allCallersReady.await(5, TimeUnit.SECONDS));
            assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));
            releaseFetch.countDown();

            for (Future<ActiveMappingPackage> future : futures) {
                assertEquals("v2", future.get(5, TimeUnit.SECONDS).version());
            }
            assertEquals(1, sftpCalls.get(), "All concurrent callers should coalesce into a single SFTP fetch");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Unsafe version path in active.json is rejected safely and falls back to newest version")
    void unsafeVersionInActiveJsonFallsBackToNewest() {
        nouryonWithThreeVersions();
        file(ROOT + "/nouryon/active.json", """
                { "inbound": { "version": "../other" } }
                """);

        assertEquals("v3", storage.getActivePackage("nouryon", "inbound").version());
    }

    @Test
    @DisplayName("LRU partial eviction retains hot customers when cache exceeds MAX_CACHE_ENTRIES instead of clearing all")
    void lruPartialEvictionRetainsHotCustomerEntries() {
        SharedSftpProperties cachingProps = new SharedSftpProperties(
                "localhost", 22, "shareduser", "", null, ROOT, true, 0, 0, 60_000L);
        AtomicInteger sftpReads = new AtomicInteger();
        doAnswer(invocation -> {
            sftpReads.incrementAndGet();
            SessionCallback<SftpClient.DirEntry, Object> callback = invocation.getArgument(0);
            return callback.doInSession(session);
        }).when(template).execute(any());
        SftpMappingPackageStorage cachedStorage = new SftpMappingPackageStorage(
                template, cachingProps, new ObjectMapper(), clock);

        String activeJson = """
                { "inbound": { "version": "v1" } }
                """;
        String pkgJson = """
                { "schema_version": "1.0", "meta": { "package_version": "v1" }, "mappings": [] }
                """;
        file(ROOT + "/hot-customer/active.json", activeJson);
        file(ROOT + "/hot-customer/v1/inbound/MPackage.json", pkgJson);

        cachedStorage.getActivePackage("hot-customer", "inbound");
        assertEquals(1, sftpReads.get());

        for (int i = 0; i < 260; i++) {
            String cold = "cold-" + i;
            file(ROOT + "/" + cold + "/active.json", activeJson);
            file(ROOT + "/" + cold + "/v1/inbound/MPackage.json", pkgJson);
            cachedStorage.getActivePackage(cold, "inbound");
            if (i % 50 == 0) {
                cachedStorage.getActivePackage("hot-customer", "inbound");
            }
        }

        int readsBeforeHotCheck = sftpReads.get();
        cachedStorage.getActivePackage("hot-customer", "inbound");
        assertEquals(readsBeforeHotCheck, sftpReads.get(),
                "Frequently accessed hot-customer must remain cached after LRU eviction");
    }

    // nouryon with v1, v2 and v3 for inbound
    private void nouryonWithThreeVersions() {
        folder(ROOT, "nouryon");
        folder(ROOT + "/nouryon", "v1", "v2", "v3");
        for (String version : new String[] {"v1", "v2", "v3"}) {
            folder(ROOT + "/nouryon/" + version, "inbound");
            packageFolder(ROOT + "/nouryon/" + version + "/inbound", version);
        }
    }

    // A folder with the given subfolders
    private void folder(String path, String... subfolders) {
        SftpClient.DirEntry[] entries = new SftpClient.DirEntry[subfolders.length];
        for (int i = 0; i < subfolders.length; i++) {
            entries[i] = dirEntry(subfolders[i]);
        }
        try {
            when(session.exists(path)).thenReturn(true);
            when(session.list(path)).thenReturn(entries);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // A type folder (e.g. /Packages/nouryon/v2/inbound) with an MPackage.json
    private void packageFolder(String typePath, String version) {
        try {
            when(session.exists(typePath)).thenReturn(true);
            when(session.list(typePath)).thenReturn(new SftpClient.DirEntry[] {fileEntry("MPackage.json")});
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        file(typePath + "/MPackage.json", """
                {
                  "schema_version": "1.0",
                  "meta": {
                    "client_name": "nouryon",
                    "package_version": "%s",
                    "package_type": "inbound",
                    "date_created": "2024-06-19T12:00:00Z",
                    "user_created": "analist_a"
                  },
                  "mappings": [ { "target": "Order/DeliveryDate", "source": "E1EDK03/DATUM" } ]
                }
                """.formatted(version));
    }

    // A file with the given content
    private void file(String path, String content) {
        try {
            when(session.exists(path)).thenReturn(true);
            when(session.readRaw(path))
                    .thenAnswer(invocation -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static SftpClient.DirEntry dirEntry(String name) {
        SftpClient.Attributes attributes = new SftpClient.Attributes();
        attributes.setType(SftpConstants.SSH_FILEXFER_TYPE_DIRECTORY);
        attributes.setPermissions(0040755);
        return new SftpClient.DirEntry(name, name, attributes);
    }

    private static SftpClient.DirEntry fileEntry(String name) {
        SftpClient.Attributes attributes = new SftpClient.Attributes();
        attributes.setType(SftpConstants.SSH_FILEXFER_TYPE_REGULAR);
        attributes.setPermissions(0100644);
        return new SftpClient.DirEntry(name, name, attributes);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
