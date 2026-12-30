/*
 * Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
 * Licensed under the Apache License, Version 2.0: http://www.apache.org/licenses/LICENSE-2.0
 */

package com.supertokens.session;

import android.content.Context;

import java.io.IOException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Allows one refresh at a time per process, whichever transport starts it. */
final class RefreshCoordinator {
    private static final ReentrantLock refreshLock = new ReentrantLock();

    private RefreshCoordinator() {}

    /** @param requestLock the calling transport's lock, which keeps its own requests from overlapping the refresh */
    static void lock(ReentrantReadWriteLock requestLock) {
        requestLock.writeLock().lock();
        // Never wait for another refresh while holding requestLock: a hook running inside that refresh
        // may be making a request on this transport, and the two would deadlock.
        while (!refreshLock.tryLock()) {
            requestLock.writeLock().unlock();
            refreshLock.lock();
            refreshLock.unlock();
            requestLock.writeLock().lock();
        }
        SessionStore.enterRefreshLock();
    }

    static void unlock(ReentrantReadWriteLock requestLock) {
        refreshLock.unlock();
        requestLock.writeLock().unlock();
        SessionStore.leaveRefreshLock();
    }

    /**
     * The outcome for a refresh requested by a hook (header provider, interceptor) running inside a refresh on
     * this thread, or null if there is none. It can neither wait for that refresh nor reuse its refresh token.
     */
    static Utils.Unauthorised resolveNested(Context context, Utils.LocalSessionState requested) {
        if (!refreshLock.isHeldByCurrentThread()) return null;
        SuperTokens.SessionSnapshot current = SessionStore.read(context);
        if (current != requested.snapshot) {
            return new Utils.Unauthorised(Utils.Unauthorised.UnauthorisedStatus.RETRY);
        }
        if (!current.doesSessionExist()) {
            return new Utils.Unauthorised(Utils.Unauthorised.UnauthorisedStatus.SESSION_EXPIRED);
        }
        return new Utils.Unauthorised(Utils.Unauthorised.UnauthorisedStatus.API_ERROR,
                new IOException("A session refresh is already in progress on this thread"));
    }
}
