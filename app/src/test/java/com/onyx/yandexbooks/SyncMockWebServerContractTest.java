package com.onyx.yandexbooks;

import com.onyx.yandexbooks.core.api.YandexBooksApiClient;
import com.onyx.yandexbooks.core.api.models.Book;
import com.onyx.yandexbooks.core.api.models.ReadingProgress;
import com.onyx.yandexbooks.core.auth.TokenStorage;
import com.onyx.yandexbooks.core.network.ServerTimeClock;
import com.onyx.yandexbooks.core.storage.DatabaseHelper;
import com.onyx.yandexbooks.core.sync.ProgressOutboxController;
import com.onyx.yandexbooks.core.sync.SyncEngineFSM;
import com.onyx.yandexbooks.core.sync.SyncLibraryStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 12 контрактных HTTP/GraphQL сценариев протокола Яндекс Книг v6.89 против реального MockWebServer.
 */
class SyncMockWebServerContractTest {

    private MockWebServer primaryServer;
    private MockWebServer fallbackServer;
    private InMemorySyncStore store;
    private TokenStorage tokenStorage;
    private YandexBooksApiClient client;

    @BeforeEach
    void setUp() throws Exception {
        primaryServer = new MockWebServer();
        fallbackServer = new MockWebServer();
        primaryServer.start();
        fallbackServer.start();

        YandexBooksApiClient.clearLastExpiredAuthEpoch();
        YandexBooksApiClient.setAuthExpiredListener(null);
        ServerTimeClock.getInstance().resetForLogout();
        ProgressOutboxController.getInstance().resetForLogout();

        store = new InMemorySyncStore();
        tokenStorage = TokenStorage.createInMemoryForTest("test_oauth_token_123", "contract.tester");

        OkHttpClient okHttp = new OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(3, TimeUnit.SECONDS)
                .build();

        String base = primaryServer.url("/api/v5").toString();
        String gqPrimary = primaryServer.url("/graphql").toString();
        String gqFallback = fallbackServer.url("/node-api/p-graphql/").toString();
        client = new YandexBooksApiClient(
                tokenStorage,
                okHttp,
                new YandexBooksApiClient.EndpointConfig(base, base, gqPrimary, gqFallback)
        );
    }

    @AfterEach
    void tearDown() throws Exception {
        YandexBooksApiClient.setAuthExpiredListener(null);
        primaryServer.shutdown();
        fallbackServer.shutdown();
    }

    @Test
    void scenario01_syncStateNoopSkipsPullWhenChangesCountMatches() throws Exception {
        store.updateMaxLibraryChangesCount(105L);
        store.setSyncMeta("rest_last_sync_time", "100");
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"sync_state\":{\"changes_count\":105,\"full_sync_before\":80,\"current_time\":1700000000}}"));

        YandexBooksApiClient.SyncStateResult st = client.fetchSyncStateSync();
        assertTrue(st.success);
        assertEquals(105L, st.changesCount);
        assertEquals(80L, st.fullSyncBefore);

        SyncEngineFSM.DeltaAction action = SyncEngineFSM.decideDeltaSync(100L, st.fullSyncBefore, store.getMaxLibraryChangesCount(), st.changesCount);
        assertEquals(SyncEngineFSM.DeltaAction.NOOP, action);
        assertEquals(1, primaryServer.getRequestCount());
    }

    @Test
    void scenario02_syncStateIncrementalPullAppliesCardsAndUpdatesCursor() throws Exception {
        store.updateMaxLibraryChangesCount(100L);
        store.setSyncMeta("rest_last_sync_time", "100");
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"sync_state\":{\"changes_count\":120,\"full_sync_before\":80,\"current_time\":1700000100}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[{\"uuid\":\"card-1\",\"changes_count\":120,\"state\":\"reading\",\"progress\":42,\"book\":{\"uuid\":\"book-1\",\"title\":\"Test Book\",\"authors\":[\"Author A\"]}}]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[]}"));

        YandexBooksApiClient.SyncStateResult st = client.fetchSyncStateSync();
        assertEquals(SyncEngineFSM.DeltaAction.INCREMENTAL_SYNC,
                SyncEngineFSM.decideDeltaSync(100L, st.fullSyncBefore, store.getMaxLibraryChangesCount(), st.changesCount));

        AtomicInteger applied = new AtomicInteger(0);
        boolean ok = client.fetchLibraryCardsDeltaSync(false, 100L, store, applied, null);
        assertTrue(ok);
        assertEquals(1, applied.get());
        assertEquals(120L, store.getMaxLibraryChangesCount());
        Book saved = store.getBookByUuid("book-1");
        assertNotNull(saved);
        assertEquals("reading", saved.getShelfType());
        assertTrue(primaryServer.takeRequest().getPath().endsWith("/profile/sync_state"));
        assertTrue(primaryServer.takeRequest().getPath().contains("/library_cards/incremental_sync?changes_count=100"));
    }

    @Test
    void scenario03_syncStateFullSyncWhenBeforeThresholdAndPrunesMissingCatalog() throws Exception {
        Book orphan = new Book("book-orphan", "Orphan", "A", "");
        orphan.setShelfType("reading");
        store.books.put("book-orphan", orphan);

        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"sync_state\":{\"changes_count\":200,\"full_sync_before\":500,\"current_time\":1700000200}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[{\"uuid\":\"card-live\",\"changes_count\":200,\"state\":\"want_to_read\",\"book\":{\"uuid\":\"book-live\",\"title\":\"Live\"}}]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody("{\"library_cards\":[]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody("{\"audio_cards\":[]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"user\":{\"library\":{\"libraryCards\":{\"cursor\":\"\",\"count\":0,\"page\":[]}}}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"user\":{\"library\":{\"books\":{\"cursor\":\"\",\"page\":[]}}}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"user\":{\"library\":{\"books\":{\"cursor\":\"\",\"page\":[]}}}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"contentsFromTimestamp\":{\"cursor\":\"\",\"lastSyncServerTimestamp\":\"2026-01-01T00:00:00Z\",\"page\":[]}}}"));

        YandexBooksApiClient.SyncStateResult st = client.fetchSyncStateSync();
        assertEquals(SyncEngineFSM.DeltaAction.FULL_SYNC,
                SyncEngineFSM.decideDeltaSync(100L, st.fullSyncBefore, 199L, st.changesCount));

        List<String> removed = new ArrayList<>();
        boolean ok = client.fetchLibraryCardsDeltaSync(true, 0L, store, null, removed);
        assertTrue(ok);
        assertNotNull(store.getBookByUuid("book-live"));
        assertNull(store.getBookByUuid("book-orphan"));
        assertTrue(removed.contains("book-orphan"));
    }

    @Test
    void scenario04_deltaPaginationAndRemovedTombstoneWinsOverPending() throws Exception {
        Book pendingBook = new Book("book-rm", "Deleted Remote", "A", "");
        pendingBook.setLocalStatus("pending");
        store.books.put("book-rm", pendingBook);

        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[{\"uuid\":\"c1\",\"changes_count\":110,\"state\":\"reading\",\"progress\":30,\"book\":{\"uuid\":\"book-p1\",\"title\":\"P1\"}}]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[{\"uuid\":\"c2\",\"changes_count\":115,\"state\":\"removed\",\"book_uuid\":\"book-rm\"}]}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_cards\":[]}"));

        List<String> removed = new ArrayList<>();
        AtomicInteger applied = new AtomicInteger(0);
        boolean ok = client.fetchLibraryCardsDeltaSync(false, 100L, store, applied, removed);
        assertTrue(ok);
        assertEquals(2, applied.get());
        assertEquals(115L, store.getMaxLibraryChangesCount());
        assertNotNull(store.getBookByUuid("book-p1"));
        assertNull(store.getBookByUuid("book-rm"));
        assertTrue(removed.contains("book-rm"));
    }

    @Test
    void scenario05_pushCardCreateShelfMismatchIssuesFollowUpPutAnd3WayMerge() throws Exception {
        Book localDone = new Book("book-create", "New", "A", "");
        localDone.setShelfType("done");
        localDone.setPercent(100.0);
        localDone.setLocalStatus("pending");
        store.books.put("book-create", localDone);

        // POST returns card initialized to "reading", forcing follow-up PUT to align to "done" ("finished")
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_card\":{\"uuid\":\"card-77\",\"state\":\"reading\",\"progress\":0,\"book\":{\"uuid\":\"book-create\",\"title\":\"New\"}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_card\":{\"uuid\":\"card-77\",\"state\":\"finished\",\"progress\":100,\"changes_count\":77,\"book\":{\"uuid\":\"book-create\",\"title\":\"New\"}}}"));

        assertTrue(client.pushLibraryCardMutationSync(localDone, store));
        RecordedRequest postReq = primaryServer.takeRequest();
        RecordedRequest putReq = primaryServer.takeRequest();
        assertEquals("POST", postReq.getMethod());
        assertEquals("PUT", putReq.getMethod());
        assertTrue(putReq.getPath().endsWith("/profile/library_cards/card-77"));
        assertEquals("card-77", store.getBookByUuid("book-create").getLibraryCardId());
        assertEquals("updated", store.getBookByUuid("book-create").getLocalStatus());
    }

    @Test
    void scenario06_pushCard422DuplicateRecoversCardIdAndRetriesPut() throws Exception {
        Book dup = new Book("book-dup", "Dup", "A", "");
        dup.setShelfType("reading");
        dup.setPercent(25.0);
        dup.setLocalStatus("pending");
        store.books.put("book-dup", dup);

        primaryServer.enqueue(new MockResponse().setResponseCode(422).setBody("{\"error\":\"already_exists\"}"));
        // Recovery lookup: GET /books/book-dup
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"book\":{\"uuid\":\"book-dup\",\"library_card\":{\"uuid\":\"card-rec\"}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_card\":{\"uuid\":\"card-rec\",\"state\":\"reading\",\"progress\":25,\"changes_count\":88}}"));

        assertTrue(client.pushLibraryCardMutationSync(dup, store));
        assertEquals("card-rec", store.getBookByUuid("book-dup").getLibraryCardId());
        assertEquals("POST", primaryServer.takeRequest().getMethod());
        assertTrue(primaryServer.takeRequest().getPath().endsWith("/books/book-dup"));
        assertEquals("PUT", primaryServer.takeRequest().getMethod());
    }

    @Test
    void scenario07_pushDelete404TreatedAsSuccessAndRemovesLocally() throws Exception {
        Book removed = new Book("book-del", "Del", "A", "");
        removed.setShelfType("removed");
        removed.setLibraryCardId("card-del-404");
        store.books.put("book-del", removed);

        primaryServer.enqueue(new MockResponse().setResponseCode(404).setBody("{\"error\":\"not_found\"}"));

        assertTrue(client.pushLibraryCardMutationSync(removed, store));
        assertNull(store.getBookByUuid("book-del"));
        RecordedRequest req = primaryServer.takeRequest();
        assertEquals("DELETE", req.getMethod());
        assertTrue(req.getPath().endsWith("/profile/library_cards/card-del-404"));
    }

    @Test
    void scenario08_http401TriggersAuthExpiredOnceWithoutWipingDb() throws Exception {
        Book existing = new Book("book-safe", "Keep Me", "A", "");
        store.books.put("book-safe", existing);

        AtomicInteger expiredCount = new AtomicInteger(0);
        YandexBooksApiClient.setAuthExpiredListener(expiredCount::incrementAndGet);

        primaryServer.enqueue(new MockResponse().setResponseCode(401).setBody("{\"error\":\"unauthorized\"}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(401).setBody("{\"error\":\"unauthorized\"}"));

        assertFalse(client.fetchSyncStateSync().success);
        assertFalse(client.fetchSyncStateSync().success);
        assertEquals(1, expiredCount.get());
        assertNotNull(store.getBookByUuid("book-safe"));
    }

    @Test
    void scenario09_graphqlPrimary503FallsBackToWebProxy() throws Exception {
        primaryServer.enqueue(new MockResponse().setResponseCode(503).setBody("<html>maintenance</html>"));
        fallbackServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"progressUpdated\":{\"value\":true}}}"));

        YandexBooksApiClient.GqlBatchResult res = client.executeProgressUpdatedBatchSync(sampleOutboxRows("doc-9"));
        assertTrue(res.confirmed);
        assertFalse(res.isServerOrGqlError);
        RecordedRequest pReq = primaryServer.takeRequest();
        RecordedRequest fReq = fallbackServer.takeRequest();
        assertEquals("okhttp/3.12.13", pReq.getHeader("User-Agent"));
        assertEquals("https://books.yandex.ru", fReq.getHeader("Origin"));
    }

    @Test
    void scenario10_graphqlBatch5xxFlagsServerThrottleWhile400IsolatesClientReject() throws Exception {
        primaryServer.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        fallbackServer.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        YandexBooksApiClient.GqlBatchResult r502 = client.executeProgressUpdatedBatchSync(sampleOutboxRows("doc-502"));
        assertFalse(r502.confirmed);
        assertTrue(r502.isServerOrGqlError);

        primaryServer.enqueue(new MockResponse().setResponseCode(400).setBody("{\"error\":\"bad_cfi\"}"));
        YandexBooksApiClient.GqlBatchResult r400 = client.executeProgressUpdatedBatchSync(sampleOutboxRows("doc-400"));
        assertFalse(r400.confirmed);
        assertTrue(r400.isClientRejected);
        assertEquals(1, fallbackServer.getRequestCount()); // 400 on primary does not spill to fallback
    }

    @Test
    void scenario11_graphql200WithTokenExpiredSignalsAuthExpiration() throws Exception {
        AtomicInteger expiredCount = new AtomicInteger(0);
        YandexBooksApiClient.setAuthExpiredListener(expiredCount::incrementAndGet);

        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"errors\":[{\"message\":\"Unauthorized\",\"extensions\":{\"code\":\"TOKEN_EXPIRED\"}}],\"data\":null}"));

        YandexBooksApiClient.GqlBatchResult res = client.executeProgressUpdatedBatchSync(sampleOutboxRows("doc-exp"));
        assertTrue(res.tokenExpired);
        assertEquals(1, expiredCount.get());
    }

    @Test
    void scenario12_pullContentsFromTimestampPaginationAndClockParsing() throws Exception {
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Date", "Wed, 21 Oct 2026 12:00:00 GMT")
                .setBody("{\"data\":{\"contentsFromTimestamp\":{\"cursor\":\"page2\",\"lastSyncServerTimestamp\":\"2026-10-21T12:00:00.000Z\",\"page\":[{\"__typename\":\"TextBook\",\"book\":{\"uuid\":\"b-gql-1\"},\"document\":{\"uuid\":\"d-1\",\"currentPosition\":{\"readAt\":\"2026-10-21T14:55:00+03:00\",\"cfi\":{\"start\":\"/6/4!/4/2:0\",\"end\":\"/6/4!/4/2:4\"}}},\"progress\":{\"progress\":0.35,\"inLibrary\":true,\"finished\":false}}]}}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"contentsFromTimestamp\":{\"cursor\":\"\",\"lastSyncServerTimestamp\":\"2026-10-21T12:00:05.000Z\",\"page\":[]}}}"));

        AtomicInteger applied = new AtomicInteger(0);
        assertTrue(client.pullContentsFromTimestampSync(store, applied));
        assertEquals(1, applied.get());
        assertEquals("2026-10-21T12:00:05.000Z", store.getSyncMeta("gql_last_v3_progress_ts", ""));
        ReadingProgress p = store.getProgress("b-gql-1");
        assertNotNull(p);
        assertEquals(35.0, p.getPercent(), 0.01);
        assertTrue(ServerTimeClock.parseIso8601ToEpochMs("2026-10-21T14:55:00+03:00") > 0L);
    }

    private static List<DatabaseHelper.ReadingOutboxRow> sampleOutboxRows(String docUuid) {
        DatabaseHelper.ReadingOutboxRow r = new DatabaseHelper.ReadingOutboxRow();
        r.id = 1L;
        r.bookUuid = "book-outbox";
        r.documentUuid = docUuid;
        r.cfiStart = "/6/4!/4/2/1:0";
        r.cfiEnd = "/6/4!/4/2/1:20";
        r.readAtMs = 1700000000000L;
        r.timezoneId = "Europe/Moscow";
        r.timespentMs = 15000L;
        r.sessionId = "sess-123";
        r.consumptionType = "CONSUMPTION";
        return Collections.singletonList(r);
    }

    @Test
    void scenario13_graphqlFallback404DoesNotTriggerClientRejectedOutboxWipe() throws Exception {
        // Primary /bapi/graphql returns 502 (server error), fallback /graphql returns 404.
        // Outbox must treat 404 on fallback as recoverable server error, NOT isClientRejected.
        primaryServer.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        fallbackServer.enqueue(new MockResponse().setResponseCode(404).setBody("Not Found"));

        YandexBooksApiClient.GqlBatchResult r404 =
                client.executeProgressUpdatedBatchSync(sampleOutboxRows("doc-404"));
        assertFalse(r404.confirmed);
        assertFalse(r404.isClientRejected, "Fallback 404 must not delete outbox rows as client rejection");
        assertTrue(r404.isServerOrGqlError, "Fallback 404 should be classified as recoverable server error");
    }

    @Test
    void scenario14_pushDoneRecoversViaPatchWhenPutReturnsStaleReadingState() throws Exception {
        InMemorySyncStore store = new InMemorySyncStore();
        Book b = new Book("book-fin-1", "Done Book", "Author", "");
        b.setLibraryCardId("card-fin-1");
        b.setShelfType("done");
        b.setLocalStatus("pending");
        b.setPercent(100.0);
        b.setCfi("epubcfi(/6/50!/4/2/1:0)");
        store.books.put("book-fin-1", b);

        // Server ignores PUT state="finished" and echoes state="reading", then honors PATCH
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{\"library_card\":{\"uuid\":\"card-fin-1\",\"state\":\"reading\",\"progress\":0.94,\"changes_count\":101}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{\"library_card\":{\"uuid\":\"card-fin-1\",\"state\":\"finished\",\"progress\":1.0,\"changes_count\":102}}"));

        assertTrue(client.pushLibraryCardMutationSync(b, store));
        Book updated = store.books.get("book-fin-1");
        assertNotNull(updated);
        assertEquals("done", updated.getShelfType());
        assertEquals("updated", updated.getLocalStatus());

        RecordedRequest putReq = primaryServer.takeRequest();
        RecordedRequest patchReq = primaryServer.takeRequest();
        assertEquals("PUT", putReq.getMethod());
        assertEquals("PATCH", patchReq.getMethod());
        String putBody = putReq.getBody().readUtf8();
        assertTrue(putBody.contains("\"state\":\"finished\""), putBody);
        assertTrue(putBody.contains("\"progress\":100"), putBody);
        assertFalse(putBody.contains("\"cfi\""), "Finished card PUT must not attach mid-book CFI: " + putBody);
    }

    @Test
    void scenario15_pushDoneKeepsPendingWhenServerRejectsStateChange() throws Exception {
        InMemorySyncStore store = new InMemorySyncStore();
        Book b = new Book("book-fin-2", "Done Book 2", "Author", "");
        b.setLibraryCardId("card-fin-2");
        b.setShelfType("done");
        b.setLocalStatus("pending");
        b.setPercent(100.0);
        store.books.put("book-fin-2", b);

        primaryServer.enqueue(new MockResponse().setResponseCode(422).setBody("{\"error\":\"unprocessable\"}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(422).setBody("{\"error\":\"unprocessable\"}"));

        assertFalse(client.pushLibraryCardMutationSync(b, store));
        Book stillPending = store.books.get("book-fin-2");
        assertNotNull(stillPending);
        assertEquals("done", stillPending.getShelfType());
        assertEquals("pending", stillPending.getLocalStatus());
    }

    @Test
    void scenario16_sendReadingProgressOnSyncThreadDoesNotDeadlockSyncExecutor() throws Exception {
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"library_card\":{\"uuid\":\"card-sync-16\",\"state\":\"finished\",\"progress\":1.0,\"changes_count\":103}}"));
        primaryServer.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"data\":{\"progressUpdated\":{\"value\":true}}}"));

        ReadingProgress prog = new ReadingProgress("book-sync-16", 100.0, 0, 0, 0, 1700000300000L);
        prog.setDocumentUuid("doc-sync-16");
        prog.setLibraryCardId("card-sync-16");
        prog.setCfi("/6/2!/4/2/1:0");

        java.util.concurrent.atomic.AtomicBoolean callbackSuccess = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.Future<?> future = com.onyx.yandexbooks.core.concurrency.AppExecutors.getInstance().sync()
                .submit(() -> client.sendReadingProgressOnSyncThread(prog, "finished",
                        new YandexBooksApiClient.ApiCallback<Boolean>() {
                            @Override
                            public void onSuccess(Boolean result) {
                                callbackSuccess.set(Boolean.TRUE.equals(result));
                            }

                            @Override
                            public void onError(String errorMessage) {
                                callbackSuccess.set(false);
                            }
                        }));

        future.get(3, TimeUnit.SECONDS);
        assertTrue(callbackSuccess.get(), "Inline sync-thread dispatch must succeed promptly without deadlocking sync()");
    }

    @Test
    void scenario17_sendReadingProgressWithFinishedShelfFailsWhenStateMutationRejected() throws Exception {
        primaryServer.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override
            public okhttp3.mockwebserver.MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath() != null ? request.getPath() : "";
                if (path.contains("/graphql")) {
                    return new MockResponse().setResponseCode(200)
                            .setBody("{\"data\":{\"progressUpdated\":{\"value\":true}}}");
                }
                if (path.contains("/books/") && path.contains("/progress")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"ok\":true}");
                }
                // All library_cards state mutations fail (500)
                return new MockResponse().setResponseCode(500).setBody("{\"error\":\"server\"}");
            }
        });

        ReadingProgress prog = new ReadingProgress("book-sync-17", 100.0, 5, 10, 0, 1700000400000L);
        prog.setDocumentUuid("doc-sync-17");
        prog.setLibraryCardId("card-sync-17");
        prog.setCfi("/6/12!/4/20/1:0");

        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean succeeded = new java.util.concurrent.atomic.AtomicBoolean(false);
        client.sendReadingProgressOnSyncThread(prog, "finished",
                new YandexBooksApiClient.ApiCallback<Boolean>() {
                    @Override
                    public void onSuccess(Boolean result) {
                        succeeded.set(Boolean.TRUE.equals(result));
                        latch.countDown();
                    }

                    @Override
                    public void onError(String errorMessage) {
                        succeeded.set(false);
                        latch.countDown();
                    }
                });

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Callback must fire");
        assertFalse(succeeded.get(),
                "Explicit finished shelf transition must NOT report success when server card state mutation failed");
    }

    @Test
    void scenario18_audioCardsListeningPromotesDualAndLinkedOnlyWithoutDemotingActiveText() throws Exception {
        // Dual book with own pending text card (0%) -> must be promoted to reading by audio state="listening"
        Book dualPending = new Book("text-dual", "Dual Pending", "Author", "");
        dualPending.setLibraryCardId("card-dual");
        dualPending.setShelfType("to_read");
        dualPending.setPercent(0.0);
        dualPending.setChangesCount(10L);
        dualPending.setUpdatedAtMs(1000L);
        store.books.put("text-dual", dualPending);

        // Active reading text book linked to pending audiobook -> must NOT be demoted to to_read
        Book activeReading = new Book("text-active", "Active Reading", "Author", "");
        activeReading.setLibraryCardId("card-active");
        activeReading.setShelfType("reading");
        activeReading.setPercent(45.0);
        activeReading.setCfi("/6/8!/4/10/1:0");
        activeReading.setChangesCount(12L);
        activeReading.setUpdatedAtMs(5000L);
        store.books.put("text-active", activeReading);

        primaryServer.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath() != null ? request.getPath() : "";
                if (path.contains("/audio_cards/full_sync")) {
                    return new MockResponse().setResponseCode(200).setBody(
                            "{\"audio_cards\":["
                                    + "{\"uuid\":\"ac-1\",\"changes_count\":10,\"state\":\"listening\",\"progress\":37,\"accessed_at\":2000,\"audiobook\":{\"uuid\":\"ab-dual\",\"linked_book_uuids\":[\"text-dual\"]}},"
                                    + "{\"uuid\":\"ac-2\",\"changes_count\":11,\"state\":\"pending\",\"progress\":0,\"accessed_at\":6000,\"audiobook\":{\"uuid\":\"ab-active\",\"linked_book_uuids\":[\"text-active\"]}},"
                                    + "{\"uuid\":\"ac-3\",\"changes_count\":12,\"state\":\"listening\",\"progress\":62,\"accessed_at\":3000,\"audiobook\":{\"uuid\":\"ab-only-link\",\"linked_book_uuids\":[\"text-new\"]}}"
                                    + "]}"
                    );
                }
                if (path.endsWith("/books/text-new")) {
                    return new MockResponse().setResponseCode(200).setBody(
                            "{\"book\":{\"uuid\":\"text-new\",\"title\":\"Linked Text\",\"authors\":[\"A\"]}}"
                    );
                }
                return new MockResponse().setResponseCode(404).setBody("{}");
            }
        });

        java.util.Set<String> snapshot = new java.util.HashSet<>();
        snapshot.add("text-dual");
        snapshot.add("text-active");
        int applied = client.syncAudioCardsDeltaSync(store, snapshot, new java.util.HashSet<>(), true);
        assertTrue(applied >= 2);

        Book resDual = store.getBookByUuid("text-dual");
        assertNotNull(resDual);
        assertEquals("reading", resDual.getShelfType());
        assertEquals("ab-dual", resDual.getLinkedAudioUuid());
        assertEquals(37.0, resDual.getAudioPercent(), 0.01);
        assertEquals(0.0, resDual.getPercent(), 0.01);

        Book resActive = store.getBookByUuid("text-active");
        assertNotNull(resActive);
        assertEquals("reading", resActive.getShelfType());
        assertEquals(45.0, resActive.getPercent(), 0.01);
        assertEquals("/6/8!/4/10/1:0", resActive.getCfi());

        Book resNew = store.getBookByUuid("text-new");
        assertNotNull(resNew);
        assertEquals("reading", resNew.getShelfType());
        assertEquals("ab-only-link", resNew.getLinkedAudioUuid());
        assertEquals(62.0, resNew.getAudioPercent(), 0.01);
        assertTrue(snapshot.contains("text-new"));
    }

    @Test
    void scenario19_userLibraryFallbackRecoversOpenedTextBookSerialAndAudioBookWithoutWipingProgress() throws Exception {
        // Existing reading book with progress & CFI must NOT be wiped by UserLibrary(OPENED) progress=0
        Book existingRead = new Book("tb-existing", "Existing Read", "A", "");
        existingRead.setLibraryCardId("card-ex");
        existingRead.setShelfType("to_read");
        existingRead.setPercent(33.5);
        existingRead.setCfi("/6/6!/4/4/1:0");
        existingRead.setChangesCount(5L);
        store.books.put("tb-existing", existingRead);

        java.util.concurrent.atomic.AtomicInteger openedCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger allCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        primaryServer.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath() != null ? request.getPath() : "";
                String body = request.getBody().clone().readUtf8();
                if (path.contains("/library_cards/full_sync")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"library_cards\":[]}");
                }
                if (path.contains("/profile/counters")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"counters\":{\"total\":3,\"reading\":3}}");
                }
                if (path.contains("/profile/library_cards")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"library_cards\":[]}");
                }
                if (path.contains("/audio_cards/full_sync")) {
                    return new MockResponse().setResponseCode(200).setBody("{\"audio_cards\":[]}");
                }
                if (path.endsWith("/audiobooks/ab-gql")) {
                    return new MockResponse().setResponseCode(200).setBody(
                            "{\"audiobook\":{\"uuid\":\"ab-gql\",\"linked_book_uuids\":[\"tb-from-audio\"]}}"
                    );
                }
                if (path.endsWith("/books/tb-serial")) {
                    return new MockResponse().setResponseCode(200).setBody(
                            "{\"book\":{\"uuid\":\"tb-serial\",\"title\":\"Serial Title\",\"authors\":[\"S Author\"]}}"
                    );
                }
                if (path.endsWith("/books/tb-from-audio")) {
                    return new MockResponse().setResponseCode(200).setBody(
                            "{\"book\":{\"uuid\":\"tb-from-audio\",\"title\":\"From Audio\",\"authors\":[\"A Author\"]}}"
                    );
                }
                if (path.contains("/graphql")) {
                    if (body.contains("\"UserLibraryCards\"")) {
                        return new MockResponse().setResponseCode(200).setBody(
                                "{\"data\":{\"user\":{\"library\":{\"libraryCards\":{\"cursor\":\"\",\"count\":0,\"page\":[]}}}}}"
                        );
                    }
                    if (body.contains("\"UserLibrary\"") && body.contains("\"OPENED\"")) {
                        openedCalls.incrementAndGet();
                        return new MockResponse().setResponseCode(200).setBody(
                                "{\"data\":{\"user\":{\"library\":{\"books\":{\"cursor\":\"\",\"page\":["
                                        + "{\"__typename\":\"TextBook\",\"book\":{\"uuid\":\"tb-existing\",\"name\":\"Existing Read\",\"authors\":[]},\"progress\":{\"finished\":false,\"inLibrary\":true,\"progress\":0}},"
                                        + "{\"__typename\":\"TextSerial\",\"book\":{\"uuid\":\"tb-serial\",\"name\":\"Serial Title\",\"authors\":[]}},"
                                        + "{\"__typename\":\"AudioBook\",\"book\":{\"uuid\":\"ab-gql\",\"name\":\"Audio GQL\",\"authors\":[]},\"progress\":{\"finished\":false,\"inLibrary\":true,\"progress\":0.25}}"
                                        + "]}}}}}"
                        );
                    }
                    if (body.contains("\"UserLibrary\"") && body.contains("\"ALL\"")) {
                        allCalls.incrementAndGet();
                        return new MockResponse().setResponseCode(200).setBody(
                                "{\"data\":{\"user\":{\"library\":{\"books\":{\"cursor\":\"\",\"page\":[]}}}}}"
                        );
                    }
                    if (body.contains("\"GetContentsFromTimestamp\"")) {
                        return new MockResponse().setResponseCode(200).setBody(
                                "{\"data\":{\"contentsFromTimestamp\":{\"cursor\":\"\",\"lastSyncServerTimestamp\":\"2026-01-01T00:00:00Z\",\"page\":[]}}}"
                        );
                    }
                }
                return new MockResponse().setResponseCode(404).setBody("{}");
            }
        });

        List<String> removed = new ArrayList<>();
        boolean ok = client.fetchLibraryCardsDeltaSync(true, 0L, store, null, removed);
        assertTrue(ok);
        assertEquals(1, openedCalls.get());
        assertEquals(1, allCalls.get());

        Book resEx = store.getBookByUuid("tb-existing");
        assertNotNull(resEx);
        assertEquals("reading", resEx.getShelfType());
        assertEquals(33.5, resEx.getPercent(), 0.01);
        assertEquals("/6/6!/4/4/1:0", resEx.getCfi());

        Book resSerial = store.getBookByUuid("tb-serial");
        assertNotNull(resSerial);
        assertEquals("reading", resSerial.getShelfType());

        Book resFromAudio = store.getBookByUuid("tb-from-audio");
        assertNotNull(resFromAudio);
        assertEquals("reading", resFromAudio.getShelfType());
        assertEquals("ab-gql", resFromAudio.getLinkedAudioUuid());
        assertEquals(25.0, resFromAudio.getAudioPercent(), 0.01);
    }

    @Test
    void scenario20_nestedBookLibraryCardIsParsedFromBookDetailEndpoint() throws Exception {
        primaryServer.enqueue(new MockResponse().setResponseCode(200).setBody(
                "{\"book\":{"
                        + "\"uuid\":\"krmU14yI\","
                        + "\"title\":\"Nested Card Book\","
                        + "\"authors\":[\"Author N\"],"
                        + "\"library_card\":{"
                        + "\"uuid\":\"lc-nested-1\","
                        + "\"state\":\"reading\","
                        + "\"progress\":0.42,"
                        + "\"cfi\":\"/6/4!/4/8/1:0\","
                        + "\"changes_count\":587,"
                        + "\"updated_at\":1700001000"
                        + "}}}"
        ));

        Book parsed = client.getBookSeriesInfoSync("krmU14yI");
        assertNotNull(parsed);
        assertEquals("krmU14yI", parsed.getUuid());
        assertEquals("lc-nested-1", parsed.getLibraryCardId());
        assertEquals("reading", parsed.getShelfType());
        assertEquals(42.0, parsed.getPercent(), 0.1);
        assertEquals("/6/4!/4/8/1:0", parsed.getCfi());
        assertEquals(587L, parsed.getChangesCount());
        assertEquals(1700001000000L, parsed.getUpdatedAtMs());
    }

    static final class InMemorySyncStore implements SyncLibraryStore {
        final Map<String, Book> books = new HashMap<>();
        final Map<String, ReadingProgress> progressMap = new HashMap<>();
        final Map<String, String> meta = new HashMap<>();
        long maxChanges = 0L;

        @Override public Book getBookByUuid(String uuid) { return books.get(uuid); }
        @Override public void saveProgress(ReadingProgress p) { if (p != null) progressMap.put(p.getBookUuid(), p); }
        @Override public ReadingProgress getProgress(String u) { return progressMap.get(u); }
        @Override public void enqueueOfflineProgress(ReadingProgress p) { saveProgress(p); }
        @Override public void markProgressSynced(String u, long ts) {
            ReadingProgress p = progressMap.get(u);
            if (p != null) p.setSyncedWithServer(true);
        }
        @Override public void removeFromSyncQueue(String u) {}
        @Override public void updateBookCardId(String u, String c) {
            Book b = books.get(u);
            if (b != null) b.setLibraryCardId(c);
        }
        @Override public void updateBookDocumentUuid(String u, String d) {
            Book b = books.get(u);
            if (b != null) b.setDocumentUuid(d);
        }
        @Override public void deleteBookSafely(String u) { books.remove(u); }
        @Override public boolean deleteBookIfStillRemoved(String u) {
            Book cur = books.get(u);
            if (cur != null && !"removed".equals(cur.getShelfType())) return false;
            return books.remove(u) != null;
        }
        @Override public boolean applyRemoteLibraryCardWithConflictRulesTracked(Book remoteBook, boolean isRemoved) {
            if (remoteBook == null || remoteBook.getUuid() == null) return false;
            if (isRemoved) return books.remove(remoteBook.getUuid()) != null;
            books.put(remoteBook.getUuid(), remoteBook);
            if (remoteBook.getChangesCount() > maxChanges) maxChanges = remoteBook.getChangesCount();
            return true;
        }
        @Override public void applyPushResponseWith3WayMerge(Book oldSnapshot, Book serverResponse) {
            Book cur = books.get(oldSnapshot.getUuid());
            if (cur == null) return;
            SyncEngineFSM.MergeOutcome m = SyncEngineFSM.resolvePushResponse3WayMerge(oldSnapshot, cur, serverResponse);
            if (m != null) {
                if (m.cardId != null) cur.setLibraryCardId(m.cardId);
                if (m.changesCount > 0L) cur.setChangesCount(m.changesCount);
                if (m.shelfType != null) cur.setShelfType(m.shelfType);
                if (m.applyPercent) cur.setPercent(m.percent);
                cur.setLocalStatus(m.localStatus);
            }
        }
        @Override public String getSyncMeta(String k, String d) { return meta.getOrDefault(k, d); }
        @Override public void setSyncMeta(String k, String v) { meta.put(k, v); }
        @Override public long getMaxLibraryChangesCount() { return maxChanges; }
        @Override public void updateMaxLibraryChangesCount(long cc) { if (cc > maxChanges) maxChanges = cc; }
        @Override public void markBookLocalStatus(String u, String s, String ls, long ts) {
            Book b = books.get(u);
            if (b != null) { b.setShelfType(s); b.setLocalStatus(ls); b.setUpdatedAtMs(ts); }
        }
        @Override public void clearPendingShelfMoveIfMatches(String u, String s) {}
        @Override public void markCloudResetSynced(String u) {}
        @Override public List<ReadingProgress> getUnsyncedProgressList() { return new ArrayList<>(); }
        @Override public List<Book> getBooksNeedingCloudReset() { return new ArrayList<>(); }
        @Override public List<Book> getPendingShelfMoves() { return new ArrayList<>(); }
        @Override public List<String> pruneCatalogBooksAbsentFromSnapshot(Set<String> active) {
            List<String> rm = new ArrayList<>();
            for (String id : new ArrayList<>(books.keySet())) {
                if (!active.contains(id)) {
                    books.remove(id);
                    rm.add(id);
                }
            }
            return rm;
        }
        @Override public boolean applyRemoteProgressV3(String u, String doc, String s, String e,
                                                       double pct, long ts, String src, boolean inLib, boolean fin) {
            ReadingProgress p = new ReadingProgress(u, pct, 0, 0, 0, ts);
            p.setDocumentUuid(doc);
            p.setCfi(s);
            progressMap.put(u, p);
            return true;
        }
    }
}
