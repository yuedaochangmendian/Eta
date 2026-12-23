package io.github.mangi.eta.hook.navigation;

import android.content.ContentResolver;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import java.util.Objects;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/** Resolves accessibility window IDs away from WindowManager locks. */
final class NavigationInsetMarkerClient {
    record Match(IBinder window, String pkg, String id) {}
    private record Reading(IBinder service, Match match) {}

    private final Handler main;
    private final IntFunction<IBinder> windowToken;
    private final Consumer<Match> changed;
    private final ContentObserver observer;
    private ContentResolver resolver;
    private IBinder lifetime;
    private IBinder.DeathRecipient death;
    private boolean registered, querying, refreshPending;
    private long generation;

    NavigationInsetMarkerClient(Handler main, IntFunction<IBinder> windowToken, Consumer<Match> changed) {
        this.main = main;
        this.windowToken = windowToken;
        this.changed = changed;
        observer = new ContentObserver(main) {
            @Override public void onChange(boolean selfChange) { query(); }
        };
    }

    void watch(ContentResolver source) {
        if (source == resolver && (source == null || registered)) return;
        if (registered) {
            resolver.unregisterContentObserver(observer);
            registered = false;
        }
        resolver = source;
        generation++;
        clearBinding();
        changed.accept(null);
        if (source == null) return;
        if (!registered) {
            try {
                resolver.registerContentObserver(NavigationInsetMarkerProvider.URI, false, observer);
                registered = true;
            } catch (RuntimeException unavailable) { return; }
        }
        query();
    }

    private void query() {
        if (!registered) return;
        if (querying) {
            refreshPending = true;
            return;
        }
        querying = true;
        long version = generation;
        var source = resolver;
        ForkJoinPool.commonPool().execute(() -> {
            Reading value = null;
            try {
                Bundle reply = source.call(NavigationInsetMarkerProvider.URI, "window_marker", null, null);
                if (reply != null) {
                    IBinder service = reply.getBinder("service");
                    int id = reply.getInt("window", -1);
                    String pkg = reply.getString("package"), marker = reply.getString("id");
                    IBinder window = id < 0 || !NavigationInsetRules.validPackage(pkg)
                            || marker != null && !NavigationInsetRules.validMarker(marker) ? null : windowToken.apply(id);
                    value = new Reading(service, window == null ? null : new Match(window, pkg, marker));
                }
            }
            catch (RuntimeException unavailable) { /* The app or the service may be stopped. */ }
            Reading result = value;
            main.post(() -> {
                querying = false;
                if (refreshPending) {
                    refreshPending = false;
                    query();
                } else if (version == generation) apply(result);
            });
        });
    }

    private void apply(Reading result) {
        IBinder token = result == null ? null : result.service();
        if (!Objects.equals(lifetime, token)) {
            boolean hadService = lifetime != null;
            clearBinding();
            if (hadService) changed.accept(null);
            if (token == null) return;
            IBinder.DeathRecipient recipient = () -> main.post(() -> {
                if (!Objects.equals(lifetime, token)) return;
                clearBinding();
                changed.accept(null);
            });
            try {
                token.linkToDeath(recipient, 0);
                lifetime = token;
                death = recipient;
            } catch (RemoteException unavailable) { return; }
        }
        if (token != null && result.match() != null) changed.accept(result.match());
    }

    private void clearBinding() {
        if (lifetime == null) return;
        try { lifetime.unlinkToDeath(death, 0); }
        catch (java.util.NoSuchElementException alreadyRemoved) { /* The token is no longer registered. */ }
        lifetime = null;
        death = null;
    }
}
