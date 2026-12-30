package com.supertokens.session;

import android.content.Context;
import java.io.IOException;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.*;
import org.mockito.Mockito;
import static org.junit.Assert.*;

public class RefreshCoordinationTest {
    private static final String REFRESH = "/auth/session/refresh";
    private static final long VALID = 4102444800000L;

    private Context context;
    private DiskBackedPreferences preferences;
    private MockWebServer server;
    private OkHttpClient client;
    private ExecutorService workers;
    private CookieHandler previousCookies;
    private CustomHeaderProvider headerProvider = type -> null;
    private final List<EventHandler.EventType> events = new CopyOnWriteArrayList<>();
    private final AtomicInteger refreshes = new AtomicInteger();
    private final CountDownLatch refreshStarted = new CountDownLatch(1), releaseRefresh = new CountDownLatch(1);

    @Before public void setUp() throws Exception {
        previousCookies = CookieHandler.getDefault();
        CookieHandler.setDefault(null);
        context = Mockito.mock(Context.class);
        server = new MockWebServer();
        server.start();
        client = client(null);
        workers = Executors.newCachedThreadPool();
        startProcess(session("old", VALID), "header");
    }

    @After public void tearDown() throws Exception {
        releaseRefresh.countDown();
        workers.shutdownNow();
        client.connectionPool().evictAll();
        client.dispatcher().executorService().shutdownNow();
        server.shutdown();
        SuperTokens.resetForTests();
        CookieHandler.setDefault(previousCookies);
    }

    private static String front(long expiry) {
        return Base64.getEncoder().encodeToString(
                ("{\"uid\":\"user\",\"ate\":" + expiry + ",\"up\":{}}").getBytes(StandardCharsets.UTF_8));
    }

    /** The preference file exactly as 0.5.4 writes it. */
    private static Map<String, String> session(String prefix, long expiry) {
        Map<String, String> stored = new HashMap<>();
        stored.put("st-storage-item-st-access-token", prefix + "-access");
        stored.put("st-storage-item-st-refresh-token", prefix + "-refresh");
        stored.put("st-storage-item-st-last-access-token-update", "1700000000000");
        stored.put("supertokens-android-fronttoken-key", front(expiry));
        stored.put("supertokens-android-anticsrf-key", prefix + "-csrf");
        return stored;
    }

    private void startProcess(Map<String, ?> disk, String tokenTransferMethod) throws Exception {
        SuperTokens.resetForTests();
        preferences = new DiskBackedPreferences(disk);
        Mockito.when(context.getSharedPreferences(Mockito.anyString(), Mockito.anyInt())).thenReturn(preferences);
        new SuperTokens.Builder(context, server.url("/").toString()).tokenTransferMethod(tokenTransferMethod)
                .maxRetryAttemptsForSessionRefresh(1).eventHandler(events::add)
                .customHeaderProvider(type -> headerProvider.getRequestHeaders(type)).build();
    }

    private void killAndRestartProcess() throws Exception { startProcess(preferences.onDisk(), "header"); }

    private OkHttpClient client(Interceptor downstream) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder().addInterceptor(new SuperTokensInterceptor())
                .readTimeout(5, TimeUnit.SECONDS);
        if (downstream != null) builder.addInterceptor(downstream);
        return builder.build();
    }

    private static MockResponse tokens(String prefix) {
        return new MockResponse().setHeader("st-access-token", prefix + "-access")
                .setHeader("st-refresh-token", prefix + "-refresh")
                .setHeader("front-token", front(VALID)).setHeader("anti-csrf", prefix + "-csrf");
    }

    private int okHttp(String path) throws IOException {
        try (Response response = client.newCall(new Request.Builder().url(server.url(path)).build()).execute()) {
            return response.code();
        }
    }

    private int urlConnection(String path) throws Exception {
        HttpURLConnection connection = SuperTokensHttpURLConnection.newRequest(server.url(path).url(), null);
        try { return connection.getResponseCode(); } finally { connection.disconnect(); }
    }

    /** Rejects the old access token and holds every refresh until the test releases it. */
    private void serveGatedRefresh(MockResponse refreshResponse) {
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                if (request.getPath().equals(REFRESH)) {
                    refreshes.incrementAndGet();
                    refreshStarted.countDown();
                    assertTrue(releaseRefresh.await(5, TimeUnit.SECONDS));
                    return refreshResponse;
                }
                return new MockResponse().setResponseCode(
                        "Bearer new-access".equals(request.getHeader("Authorization")) ? 200 : 401);
            }
        });
    }

    private <T> Future<T> startAndAwaitBlocked(Callable<T> call) throws Exception {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<T> result = workers.submit(() -> {
            thread.set(Thread.currentThread());
            return call.call();
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (result.isDone() || refreshes.get() > 1) return result;
            if (thread.get() != null && thread.get().getState() == Thread.State.WAITING) return result;
            Thread.sleep(5);
        }
        throw new AssertionError("caller neither waited nor refreshed");
    }

    private <T> void assertSharesOneRefresh(Callable<?> first, Callable<T> second, T expected) throws Exception {
        serveGatedRefresh(tokens("new"));
        Future<?> leader = workers.submit(first);
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS));
        Future<T> follower = startAndAwaitBlocked(second);
        releaseRefresh.countDown();
        leader.get(5, TimeUnit.SECONDS);
        assertEquals(expected, follower.get(5, TimeUnit.SECONDS));
        assertEquals(1, refreshes.get());
        assertStored("new");
        assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
    }

    private void assertStored(String prefix) {
        SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
        assertEquals(prefix + "-access", snapshot.accessToken);
        assertEquals(prefix + "-refresh", snapshot.refreshToken);
        assertEquals(prefix + "-csrf", snapshot.antiCsrfToken);
        assertNotNull(snapshot.frontToken);
    }

    @Test public void explicitRefreshReusesOkHttpRefresh() throws Exception {
        assertSharesOneRefresh(() -> okHttp("/ordinary"), () -> SuperTokens.attemptRefreshingSession(context), true);
    }

    @Test public void okHttpRequestReusesExplicitRefresh() throws Exception {
        assertSharesOneRefresh(() -> SuperTokens.attemptRefreshingSession(context), () -> okHttp("/ordinary"), 200);
    }

    @Test public void urlConnectionRequestReusesOkHttpRefresh() throws Exception {
        assertSharesOneRefresh(() -> okHttp("/ordinary"), () -> urlConnection("/ordinary"), 200);
    }

    @Test public void expiryCheckReusesOkHttpRefresh() throws Exception {
        startProcess(session("old", 0), "header");
        assertSharesOneRefresh(() -> okHttp("/ordinary"), () -> SuperTokens.getAccessToken(context), "new-access");
    }

    @Test public void explicitRefreshReportsSessionEndedByOkHttpRefresh() throws Exception {
        serveGatedRefresh(new MockResponse().setResponseCode(401).setHeader("front-token", "remove"));
        Future<Integer> request = workers.submit(() -> okHttp("/ordinary"));
        assertTrue(refreshStarted.await(5, TimeUnit.SECONDS));
        Future<Boolean> explicit = startAndAwaitBlocked(() -> SuperTokens.attemptRefreshingSession(context));
        releaseRefresh.countDown();
        assertEquals(401, (int) request.get(5, TimeUnit.SECONDS));
        assertFalse(explicit.get(5, TimeUnit.SECONDS));
        assertEquals(1, refreshes.get());
        assertEquals(Collections.singletonList(EventHandler.EventType.UNAUTHORISED), events);
    }

    @Test public void downstreamInterceptorCanReadTokenDuringOrdinaryRequest() throws Exception {
        startProcess(session("old", 0), "header");
        AtomicReference<String> token = new AtomicReference<>();
        client = client(chain -> {
            if (!chain.request().url().encodedPath().equals(REFRESH)) token.compareAndSet(null, SuperTokens.getAccessToken(context));
            return chain.proceed(chain.request());
        });
        releaseRefresh.countDown();
        serveGatedRefresh(tokens("new"));
        assertEquals(200, (int) workers.submit(() -> okHttp("/ordinary")).get(5, TimeUnit.SECONDS));
        assertEquals("new-access", token.get());
        assertEquals(1, refreshes.get());
    }

    @Test public void downstreamInterceptorCannotStartSecondRefreshDuringRefresh() throws Exception {
        AtomicInteger rejected = new AtomicInteger();
        client = client(chain -> {
            if (chain.request().url().encodedPath().equals(REFRESH)) {
                try { SuperTokens.attemptRefreshingSession(context); }
                catch (IOException expected) { rejected.incrementAndGet(); }
                catch (IllegalAccessException e) { throw new AssertionError(e); }
            }
            return chain.proceed(chain.request());
        });
        releaseRefresh.countDown();
        serveGatedRefresh(tokens("new"));
        assertEquals(200, (int) workers.submit(() -> okHttp("/ordinary")).get(5, TimeUnit.SECONDS));
        assertEquals(1, rejected.get());
        assertEquals(1, refreshes.get());
        assertStored("new");
    }

    @Test public void refreshHeaderProviderCanUseOtherTransportWhileItWaits() throws Exception {
        CountDownLatch providerCalled = new CountDownLatch(1), useOtherTransport = new CountDownLatch(1);
        headerProvider = type -> {
            providerCalled.countDown();
            try {
                assertTrue(useOtherTransport.await(5, TimeUnit.SECONDS));
                try { okHttp("/ordinary"); fail("the nested request cannot refresh"); } catch (IOException expected) { }
            } catch (InterruptedException e) { throw new AssertionError(e); }
            return Collections.singletonMap("X-Refresh", "1");
        };
        releaseRefresh.countDown();
        serveGatedRefresh(tokens("new"));
        Future<Boolean> explicit = workers.submit(() -> SuperTokens.attemptRefreshingSession(context));
        assertTrue(providerCalled.await(5, TimeUnit.SECONDS));
        Future<Integer> request = startAndAwaitBlocked(() -> okHttp("/ordinary"));
        useOtherTransport.countDown();
        assertTrue(explicit.get(5, TimeUnit.SECONDS));
        assertEquals(200, (int) request.get(5, TimeUnit.SECONDS));
        assertEquals(1, refreshes.get());
    }

    @Test public void refreshedTokensSurviveProcessDeathOnceSuccessIsReported() throws Exception {
        for (Callable<?> refresh : Arrays.<Callable<?>>asList(
                () -> SuperTokens.attemptRefreshingSession(context), () -> okHttp("/ordinary"))) {
            startProcess(session("old", VALID), "header");
            AtomicReference<Map<String, Object>> diskAtSuccess = new AtomicReference<>();
            SuperTokens.addSessionEventListener(event -> {
                if (event.type == EventHandler.EventType.REFRESH_SESSION) diskAtSuccess.set(preferences.onDisk());
            });
            releaseRefresh.countDown();
            serveGatedRefresh(tokens("new"));
            refresh.call();
            assertEquals("new-refresh", diskAtSuccess.get().get("st-storage-item-st-refresh-token"));
            killAndRestartProcess();
            assertStored("new");
        }
    }

    @Test public void sessionStoredBy054StaysSignedInAndRefreshes() throws Exception {
        Map<String, String> stored = session("old", 0);
        stored.put("st-storage-item-sIRTFrontend", "legacy");
        startProcess(stored, "header");
        assertStored("old");
        server.enqueue(tokens("new"));
        assertTrue(SuperTokens.doesSessionExist(context));
        assertEquals("Bearer old-refresh", server.takeRequest(5, TimeUnit.SECONDS).getHeader("Authorization"));
        killAndRestartProcess();
        assertStored("new");
        assertTrue(SuperTokens.doesSessionExist(context));
        assertFalse(events.contains(EventHandler.EventType.SIGN_OUT));
        assertFalse(events.contains(EventHandler.EventType.UNAUTHORISED));
    }

    private void assertRefreshFailsButKeepsSession(MockResponse refreshResponse) throws Exception {
        releaseRefresh.countDown();
        serveGatedRefresh(refreshResponse);
        Map<String, ?> before = preferences.getAll();
        try { SuperTokens.attemptRefreshingSession(context); fail("explicit refresh reported success"); }
        catch (IOException expected) { }
        try { okHttp("/ordinary"); fail("request refresh reported success"); }
        catch (IOException expected) { }
        assertEquals(2, refreshes.get());
        assertEquals(before, preferences.getAll());
        assertTrue(SuperTokens.doesSessionExist(context));
        assertTrue("unexpected events " + events, events.isEmpty());
    }

    @Test public void serverErrorKeepsSessionWithoutEvents() throws Exception {
        assertRefreshFailsButKeepsSession(new MockResponse().setResponseCode(503));
    }

    @Test public void timedOutRefreshKeepsSessionAndUnblocksOtherTransport() throws Exception {
        int defaultTimeout = SuperTokensHttpURLConnection.refreshTimeoutMillis;
        SuperTokensHttpURLConnection.refreshTimeoutMillis = 500;
        try {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().equals(REFRESH)) {
                        if (refreshes.incrementAndGet() > 1) return tokens("new");
                        refreshStarted.countDown();
                        releaseRefresh.await(5, TimeUnit.SECONDS);
                        return tokens("late");
                    }
                    return new MockResponse().setResponseCode(
                            "Bearer new-access".equals(request.getHeader("Authorization")) ? 200 : 401);
                }
            });
            Future<Boolean> explicit = workers.submit(() -> SuperTokens.attemptRefreshingSession(context));
            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS));
            Future<Integer> request = workers.submit(() -> okHttp("/ordinary"));
            try { explicit.get(4, TimeUnit.SECONDS); fail("expected a timeout"); }
            catch (ExecutionException expected) { assertTrue(expected.getCause() instanceof java.net.SocketTimeoutException); }
            assertEquals(200, (int) request.get(4, TimeUnit.SECONDS));
            assertStored("new");
            assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
        } finally {
            SuperTokensHttpURLConnection.refreshTimeoutMillis = defaultTimeout;
        }
    }

    @Test public void failedDiskWriteKeepsRefreshedTokensInMemory() throws Exception {
        preferences.failCommits = true;
        server.enqueue(tokens("new"));
        assertTrue(SuperTokens.attemptRefreshingSession(context));
        assertStored("new");
    }

    @Test public void unauthorisedWithoutFrontTokenKeepsSessionWithoutEvents() throws Exception {
        assertRefreshFailsButKeepsSession(new MockResponse().setResponseCode(401));
    }

    @Test public void headerRefreshWithoutRefreshTokenIsNotPublished() throws Exception {
        assertRefreshFailsButKeepsSession(tokens("new").removeHeader("st-refresh-token"));
    }

    @Test public void emptyRefreshTokenWithoutFrontTokenIsNotPublished() throws Exception {
        assertRefreshFailsButKeepsSession(tokens("new").setHeader("st-refresh-token", "").removeHeader("front-token"));
    }

    @Test public void failedRefreshDoesNotStoreAccessTokenWithoutRefreshToken() throws Exception {
        assertRefreshFailsButKeepsSession(tokens("new").setResponseCode(503).removeHeader("st-refresh-token"));
    }

    @Test public void unauthorisedWithoutFrontTokenDoesNotStoreAccessToken() throws Exception {
        assertRefreshFailsButKeepsSession(new MockResponse().setResponseCode(401).setHeader("st-access-token", "new-access"));
    }

    @Test public void unauthorisedWithAccessTokenStillClearsSession() throws Exception {
        for (String front : Arrays.asList("remove", front(VALID))) {
            startProcess(session("old", VALID), "header");
            server.enqueue(new MockResponse().setResponseCode(401)
                    .setHeader("st-access-token", "new-access").setHeader("front-token", front));
            assertFalse(SuperTokens.attemptRefreshingSession(context));
            assertNull(SuperTokens.getSessionSnapshot(context).refreshToken);
            assertNull(SuperTokens.getSessionSnapshot(context).accessToken);
        }
    }

    private List<Callable<?>> refreshOnEachTransport() {
        return Arrays.<Callable<?>>asList(() -> SuperTokens.attemptRefreshingSession(context), () -> okHttp("/ordinary"));
    }

    @Test public void sessionMovedToCookiesWithExposedAccessTokenIsPublished() throws Exception {
        releaseRefresh.countDown();
        for (Callable<?> refresh : refreshOnEachTransport()) {
            startProcess(session("old", VALID), "header");
            events.clear();
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    if (request.getPath().equals(REFRESH)) return tokens("new").setHeader("st-refresh-token", "");
                    return new MockResponse().setResponseCode(request.getHeader("Authorization") == null ? 200 : 401);
                }
            });
            refresh.call();
            SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
            assertEquals("new-access", snapshot.accessToken);
            assertNull(snapshot.refreshToken);
            assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
        }
    }

    private void assertCookieRefreshIsPublished(Callable<?> refresh) throws Exception {
        startProcess(session("old", VALID), "header");
        events.clear();
        releaseRefresh.countDown();
        serveGatedRefresh(tokens("new").removeHeader("st-refresh-token"));
        refresh.call();
        assertEquals("new-access", SuperTokens.getSessionSnapshot(context).accessToken);
        assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
    }

    @Test public void headerProviderReplacingAuthorizationMakesItACookieRefresh() throws Exception {
        headerProvider = type -> Collections.singletonMap("authorization", "Basic gateway");
        for (Callable<?> refresh : refreshOnEachTransport()) assertCookieRefreshIsPublished(refresh);
    }

    @Test public void downstreamInterceptorReplacingAuthorizationMakesItACookieRefresh() throws Exception {
        client = client(chain -> chain.request().url().encodedPath().equals(REFRESH)
                ? chain.proceed(chain.request().newBuilder().header("Authorization", "Basic gateway").build())
                : chain.proceed(chain.request()));
        assertCookieRefreshIsPublished(() -> okHttp("/ordinary"));
    }

    private void assertKeepsRotatedRefreshToken(MockResponse incomplete, String expectedAccess) throws Exception {
        for (Callable<?> refresh : refreshOnEachTransport()) {
            startProcess(session("old", 0), "header");
            events.clear();
            List<String> refreshAuthorizations = new CopyOnWriteArrayList<>();
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    if (!request.getPath().equals(REFRESH)) return new MockResponse().setResponseCode(401);
                    refreshAuthorizations.add(request.getHeader("Authorization"));
                    return refreshAuthorizations.size() == 1 ? incomplete : tokens("newest");
                }
            });
            try { refresh.call(); fail("incomplete refresh reported success"); } catch (IOException expected) { }
            assertTrue("unexpected events " + events, events.isEmpty());
            killAndRestartProcess();
            SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
            assertEquals("new-refresh", snapshot.refreshToken);
            assertEquals(expectedAccess, snapshot.accessToken);
            assertEquals("the expired front token must keep triggering a refresh", front(0), snapshot.frontToken);
            assertEquals("newest-access", SuperTokens.getAccessToken(context));
            assertEquals(Arrays.asList("Bearer old-refresh", "Bearer new-refresh"), refreshAuthorizations);
        }
    }

    @Test public void refreshWithoutAccessTokenKeepsRotatedRefreshToken() throws Exception {
        assertKeepsRotatedRefreshToken(tokens("new").removeHeader("st-access-token"), "old-access");
    }

    @Test public void refreshWithoutFrontTokenKeepsRotatedTokens() throws Exception {
        assertKeepsRotatedRefreshToken(tokens("new").removeHeader("front-token"), "new-access");
    }

    @Test public void refreshWithOnlyRefreshTokenKeepsIt() throws Exception {
        assertKeepsRotatedRefreshToken(new MockResponse().setHeader("st-refresh-token", "new-refresh"), "old-access");
    }

    @Test public void failedRefreshKeepsRotatedRefreshToken() throws Exception {
        assertKeepsRotatedRefreshToken(
                new MockResponse().setResponseCode(503).setHeader("st-refresh-token", "new-refresh"), "old-access");
    }

    @Test public void headerRefreshWithoutAnyTokensIsNotPublished() throws Exception {
        assertRefreshFailsButKeepsSession(new MockResponse().setBody("<html>captive portal</html>"));
    }

    @Test public void unauthorisedRemovalClearsSessionOnDiskAndFiresOnce() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(401).setHeader("front-token", "remove"));
        assertFalse(SuperTokens.attemptRefreshingSession(context));
        assertEquals(Collections.singletonList(EventHandler.EventType.UNAUTHORISED), events);
        killAndRestartProcess();
        SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
        assertNull(snapshot.accessToken);
        assertNull(snapshot.refreshToken);
        assertNull(snapshot.frontToken);
        assertNull(snapshot.antiCsrfToken);
    }

    @Test public void cookieRefreshNeedsNoTokenHeaders() throws Exception {
        CookieHandler.setDefault(new CookieManager());
        Map<String, String> stored = session("old", 0);
        stored.remove("st-storage-item-st-access-token");
        stored.remove("st-storage-item-st-refresh-token");
        startProcess(stored, "cookie");
        server.enqueue(new MockResponse().setHeader("front-token", front(VALID)).setHeader("anti-csrf", "new-csrf")
                .addHeader("Set-Cookie", "sAccessToken=new-access; Path=/")
                .addHeader("Set-Cookie", "sRefreshToken=new-refresh; Path=" + REFRESH));
        assertTrue(SuperTokens.doesSessionExist(context));
        server.enqueue(new MockResponse());
        assertEquals(200, urlConnection("/ordinary"));
        assertNull(server.takeRequest(5, TimeUnit.SECONDS).getHeader("Authorization"));
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS).getHeader("Cookie").contains("sAccessToken"));
        SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
        assertEquals("new-csrf", snapshot.antiCsrfToken);
        assertNull(snapshot.accessToken);
        assertNull(snapshot.refreshToken);
        assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
    }

    @Test public void sessionMovedFromHeadersToCookiesIsPublished() throws Exception {
        CookieHandler.setDefault(new CookieManager());
        server.enqueue(tokens("new").setHeader("st-access-token", "").setHeader("st-refresh-token", ""));
        assertTrue(SuperTokens.attemptRefreshingSession(context));
        SuperTokens.SessionSnapshot snapshot = SuperTokens.getSessionSnapshot(context);
        assertNull(snapshot.accessToken);
        assertNull(snapshot.refreshToken);
        assertEquals("new-csrf", snapshot.antiCsrfToken);
        assertEquals(Collections.singletonList(EventHandler.EventType.REFRESH_SESSION), events);
    }
}
