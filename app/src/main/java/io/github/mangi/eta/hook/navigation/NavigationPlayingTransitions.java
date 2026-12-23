package io.github.mangi.eta.hook.navigation;

import android.os.IBinder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.field;
import static io.github.mangi.eta.hook.navigation.NavigationFollowModule.method;

/** Reads the running tracks on Shell's executor, including an opening continued by Recents. */
record NavigationPlayingTransitions(Object shell, Executor executor, Method playing, Method remote,
                                    Field token, Field aborted) {
    static NavigationPlayingTransitions resolve(Object shell) {
        try {
            Class<?> type = shell.getClass();
            Class<?> active = Class.forName(type.getName() + "$ActiveTransition", false, type.getClassLoader());
            Method main = type.getDeclaredMethod("getMainExecutor");
            main.setAccessible(true);
            if (!(main.invoke(shell) instanceof Executor executor)) return null;
            return new NavigationPlayingTransitions(shell, executor,
                    method(type, "getPlayingTransitions", ArrayList.class),
                    method(type, "getTmpRemoteFromRecent", active, active),
                    field(active, "mToken", IBinder.class), field(active, "mAborted", boolean.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    void check(IBinder expected, Consumer<Boolean> result) {
        try {
            executor.execute(() -> result.accept(isPlaying(expected)));
        } catch (RuntimeException | LinkageError unavailable) {
            result.accept(false);
        }
    }

    private boolean isPlaying(IBinder expected) {
        try {
            for (Object track : (ArrayList<?>) playing.invoke(shell)) {
                if (aborted.getBoolean(track)) continue;
                if (expected.equals(token.get(track))) return true;
                // ColorOS can take the original transition off the track without
                // finishing it. Its finish callback then follows the Recents one.
                Object continued = remote.invoke(shell, track);
                if (continued != null && !aborted.getBoolean(continued) && expected.equals(token.get(continued)))
                    return true;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Keep the normal timeout when the firmware cannot confirm ownership.
        }
        return false;
    }
}
