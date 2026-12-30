/*
 * Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
 *
 * This software is licensed under the Apache License, Version 2.0 (the
 * "License") as published by the Apache Software Foundation.
 *
 * You may not use this file except in compliance with the License. You may
 * obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package com.supertokens.session;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.jetbrains.annotations.TestOnly;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Map;

public class SuperTokens {
    /** Immutable, coherent session read. Generation is process-local, not a persisted identity. */
    public static final class SessionSnapshot {
        public final long generation;
        public final String accessToken, refreshToken, frontToken, antiCsrfToken, lastAccessTokenUpdate;

        SessionSnapshot(long generation, String access, String refresh, String front, String csrf, String update) {
            this.generation = generation;
            accessToken = access;
            refreshToken = refresh;
            frontToken = front;
            antiCsrfToken = csrf;
            lastAccessTokenUpdate = update;
        }

        public boolean doesSessionExist() {
            return frontToken != null && lastAccessTokenUpdate != null;
        }

        String authorization(boolean refresh) {
            return accessToken != null && refreshToken != null ? "Bearer " + (refresh ? refreshToken : accessToken) : null;
        }
    }

    public static final class SessionTokens {
        public final String accessToken, refreshToken, frontToken, antiCsrfToken;

        public SessionTokens(String accessToken, String refreshToken, String frontToken, String antiCsrfToken) {
            this.accessToken = accessToken;
            this.refreshToken = refreshToken;
            this.frontToken = frontToken;
            this.antiCsrfToken = antiCsrfToken;
        }
    }

    public interface SessionListener {
        void onSessionChanged(SessionSnapshot snapshot);
    }

    /** A lifecycle event and the actual immutable state associated with its originating transition.
     * Legacy refresh event types do not by themselves imply that the session was cleared.
     */
    public static final class SessionEvent {
        public final EventHandler.EventType type;
        public final SessionSnapshot snapshot;
        public final long generation;

        SessionEvent(EventHandler.EventType type, SessionSnapshot snapshot) {
            this.type = type;
            this.snapshot = snapshot;
            this.generation = snapshot.generation;
        }
    }

    public interface SessionEventListener {
        void onSessionEvent(SessionEvent event);
    }

    public static void addSessionEventListener(SessionEventListener listener) {
        if (listener == null) throw new IllegalArgumentException("listener must not be null");
        SessionStore.eventListeners.addIfAbsent(listener);
    }

    public static void removeSessionEventListener(SessionEventListener listener) {
        SessionStore.eventListeners.remove(listener);
    }

    public static SessionSnapshot getSessionSnapshot(Context context) {
        return SessionStore.read(context);
    }

    public static boolean installSession(Context context, long expectedGeneration, SessionTokens tokens) {
        if (tokens == null) throw new IllegalArgumentException("tokens must not be null");
        SessionStore.Change change = SessionStore.replace(context, expectedGeneration, tokens);
        if (change == null) return false;
        SessionStore.flushCallbacks();
        change.dispatch();
        return true;
    }

    public static boolean clearSession(Context context, long expectedGeneration) {
        SessionStore.Change change = SessionStore.replace(context, expectedGeneration, null);
        if (change == null) return false;
        SessionStore.flushCallbacks();
        change.dispatch();
        return true;
    }

    public static void addSessionListener(SessionListener listener) {
        SessionStore.listeners.addIfAbsent(listener);
    }

    public static void removeSessionListener(SessionListener listener) {
        SessionStore.listeners.remove(listener);
    }
    static String refreshTokenUrl;
    static String signOutUrl;
    static boolean isInitCalled = false;
    static String rid;
    static Utils.NormalisedInputType config;
    static WeakReference<Context> contextWeakReference;

    @SuppressWarnings("unused")
    private static void init(
            Context applicationContext,
            @NonNull String apiDomain,
            @Nullable String apiBasePath,
            @Nullable Integer sessionExpiredStatusCode,
            @Nullable Integer maxRetryAttemptsForSessionRefresh,
            @Nullable String sessionTokenBackendDomain,
            @Nullable String tokenTransferMethod,
            @Nullable CustomHeaderProvider customHeaderProvider,
            @Nullable EventHandler eventHandler
    ) throws MalformedURLException {
        if ( SuperTokens.isInitCalled ) {
            return;
        }

        SuperTokens.config = Utils.NormalisedInputType.normaliseInputOrThrowError(
                apiDomain,
                apiBasePath,
                sessionExpiredStatusCode,
                maxRetryAttemptsForSessionRefresh,
                sessionTokenBackendDomain,
                tokenTransferMethod,
                customHeaderProvider,
                eventHandler
        );
        contextWeakReference = new WeakReference<Context>(applicationContext);
        SuperTokens.refreshTokenUrl = SuperTokens.config.apiDomain + SuperTokens.config.apiBasePath + "/session/refresh";
        SuperTokens.signOutUrl = SuperTokens.config.apiDomain + SuperTokens.config.apiBasePath + "/signout";
        SuperTokens.rid = "session";
        SuperTokens.isInitCalled = true;
    }

    @TestOnly
    public static void resetForTests() {
        FrontToken.setBeforeSnapshotReadForTests(null);
        SessionStore.reset();
        SuperTokens.isInitCalled = false;
        SuperTokens.config = null;
        SuperTokens.refreshTokenUrl = null;
        SuperTokens.signOutUrl = null;
        SuperTokens.rid = null;
        SuperTokens.contextWeakReference = null;
    }

    @TestOnly
    public static void setTokenTransferMethod(String tokenTransferMethod) {
        SuperTokens.config.tokenTransferMethod = tokenTransferMethod;
    }

    static String getApiDomain(@NonNull String url) throws MalformedURLException {
        if ( url.startsWith("http://") || url.startsWith("https://") ) {
            String[] splitArray = url.split("/");
            ArrayList<String> apiDomainArray = new ArrayList<String>();
            for(int i=0; i<=2; i++) {
                try {
                    apiDomainArray.add(splitArray[i]);
                } catch(IndexOutOfBoundsException e) {
                    throw new MalformedURLException("Invalid URL provided for refresh token endpoint");
                }
            }
            return Utils.join(apiDomainArray, "/");
        } else {
            throw new MalformedURLException("Refresh token endpoint must start with http or https");
        }
    }

    @SuppressWarnings("unused")
    public static boolean doesSessionExist(Context context) {
        try {
            JSONObject frontToken = FrontToken.getToken(context);

            if (frontToken == null) {
                return false;
            }

            long currentTimeInMillis = System.currentTimeMillis();

            long accessTokenExpiry = frontToken.getLong("ate");

            if (accessTokenExpiry < System.currentTimeMillis()) {
                Utils.LocalSessionState localSessionState = Utils.getLocalSessionState(context);
                Utils.Unauthorised response = SuperTokensHttpURLConnection.onUnauthorisedResponse(localSessionState, context);
                return isSessionUsable(response, context);
            }
        } catch (JSONException e) {
            return false;
        }

        return true;
    }

    @SuppressWarnings("unused")
    public static void signOut(Context context) throws IOException, IllegalAccessException, SuperTokensGeneralError {
        final long generation = getSessionSnapshot(context).generation;
        if (!doesSessionExist(context)) {
            SessionSnapshot snapshot = getSessionSnapshot(context);
            if (snapshot.generation == generation) {
                SessionStore.Change change = new SessionStore.Change(snapshot, false);
                change.events.add(EventHandler.EventType.SIGN_OUT);
                change.dispatch();
            }
            return;
        }

        URL signOutUrl = new URL(SuperTokens.signOutUrl);
        HttpURLConnection connection = SuperTokensHttpURLConnection.newRequest(signOutUrl, new SuperTokensHttpURLConnection.PreConnectCallback() {
            @Override
            public void doAction(HttpURLConnection con) throws IOException {
                con.setRequestMethod("POST");
                con.setRequestProperty("rid", SuperTokens.rid);
                Map<String, String> customHeaders = SuperTokens.config.customHeaderMapper.getRequestHeaders(CustomHeaderProvider.RequestType.SIGN_OUT);
                if (customHeaders != null) {
                    for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
                        con.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
        }, generation);

        if (connection == null) return;

        SuperTokensCustomHttpURLConnection responseConnection = (SuperTokensCustomHttpURLConnection) connection;
        if (!responseConnection.isResponseCurrent()) return;

        int responseCode = connection.getResponseCode();

        if (responseCode == SuperTokens.config.sessionExpiredStatusCode) {
            // refresh must have already sent session expiry event
            return;
        }

        if (responseCode >= 300) {
            if (!responseConnection.isResponseCurrent()) return;
            throw new IOException("Sign out failed with response code " + responseCode);
        }

        try {
            StringBuilder stringBuilder = new StringBuilder();
            BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream()));
            String line;

            while((line = reader.readLine()) != null) {
                stringBuilder.append(line + "\n");
            }

            String jsonString = stringBuilder.toString();

            JSONObject jsonBody = new JSONObject(new JSONTokener(jsonString));

            String statusFromResponse = jsonBody.getString("status");

            if (statusFromResponse.equals("GENERAL_ERROR")) {
                String messageFromResponse = jsonBody.getString("message");

                if (!responseConnection.isResponseCurrent()) return;
                throw new SuperTokensGeneralError(messageFromResponse);
            }
        } catch (JSONException e) {
            /*
             * Error when converting the body to json or reading from it
             */
            if (!responseConnection.isResponseCurrent()) return;
            throw new IllegalStateException(e);
        } catch (IOException e) {
            if (!responseConnection.isResponseCurrent()) return;
            throw e;
        }

        return;
    }

    public static boolean attemptRefreshingSession(Context context) throws IOException, IllegalAccessException {
        if (!SuperTokens.isInitCalled) {
            throw new IllegalAccessException("SuperTokens.init function not called");
        }

        Utils.LocalSessionState localSessionState = Utils.getLocalSessionState(context);
        Utils.Unauthorised unauthorisedResponse = SuperTokensHttpURLConnection.onUnauthorisedResponse(localSessionState, context);

        if (unauthorisedResponse.status == Utils.Unauthorised.UnauthorisedStatus.API_ERROR) {
            throw unauthorisedResponse.error;
        }

        return isSessionUsable(unauthorisedResponse, context);
    }

    // RETRY only means the session changed; another caller's refresh may have ended it.
    private static boolean isSessionUsable(Utils.Unauthorised refreshResult, Context context) {
        return refreshResult.status == Utils.Unauthorised.UnauthorisedStatus.RETRY
                && SessionStore.read(context).doesSessionExist();
    }

    public static String getUserId(Context context) {
        JSONObject tokenInfo = FrontToken.getTokenInfo(context);
        if (tokenInfo == null) {
            throw new IllegalStateException("No session exists");
        }

        try {
            return tokenInfo.getString("uid");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    public static JSONObject getAccessTokenPayloadSecurely(Context context) throws IOException {
        JSONObject tokenInfo = FrontToken.getTokenInfo(context);
        if (tokenInfo == null) {
            throw new IllegalStateException("No session exists");
        }

        try {
            long accessTokenExpiry = tokenInfo.getLong("ate");

            if (accessTokenExpiry < System.currentTimeMillis()) {
                boolean retry = attemptRefreshingSession(context);
                if (retry) {
                    return getAccessTokenPayloadSecurely(context);
                } else {
                    throw new IOException("Could not refresh session");
                }
            }

            return tokenInfo.getJSONObject("up");
        } catch (JSONException | IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String getAccessToken(Context context) {
        if (doesSessionExist(context)) {
            return Utils.getTokenForHeaderAuth(Utils.TokenType.ACCESS, context);
        }

        return null;
    }

    public static class Builder {
        String apiDomain;
        Context applicationContext;
        String apiBasePath;
        Integer sessionExpiredStatusCode;
        Integer maxRetryAttemptsForSessionRefresh;
        String sessionTokenBackendDomain;
        CustomHeaderProvider customHeaderProvider;
        EventHandler eventHandler;
        String tokenTransferMethod;

        public Builder(Context applicationContext, String apiDomain) {
            this.apiDomain = apiDomain;
            this.applicationContext = applicationContext;
        }

        public Builder apiBasePath(String apiBasePath) {
            this.apiBasePath = apiBasePath;
            return this;
        }

        public Builder sessionExpiredStatusCode(Integer sessionExpiredStatusCode) {
            this.sessionExpiredStatusCode = sessionExpiredStatusCode;
            return this;
        }

        public Builder maxRetryAttemptsForSessionRefresh(Integer maxRetryAttemptsForSessionRefresh) {
            this.maxRetryAttemptsForSessionRefresh = maxRetryAttemptsForSessionRefresh;
            return this;
        }

        public Builder sessionTokenBackendDomain(String cookieDomain) {
            this.sessionTokenBackendDomain = cookieDomain;
            return this;
        }

        public Builder customHeaderProvider(CustomHeaderProvider customHeaderProvider) {
            this.customHeaderProvider = customHeaderProvider;
            return this;
        }

        public Builder eventHandler(EventHandler eventHandler) {
            this.eventHandler = eventHandler;
            return this;
        }

        public Builder tokenTransferMethod(String tokenTransferMethod) {
            this.tokenTransferMethod = tokenTransferMethod;
            return this;
        }

        public void build() throws MalformedURLException {
            SuperTokens.init(applicationContext, apiDomain, apiBasePath, sessionExpiredStatusCode, maxRetryAttemptsForSessionRefresh, sessionTokenBackendDomain, tokenTransferMethod, customHeaderProvider, eventHandler);
        }
    }
}
