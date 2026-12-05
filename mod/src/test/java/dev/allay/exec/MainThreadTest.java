package dev.allay.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class MainThreadTest {
    @Test
    void blockedTaskRepliesEarlyWhenTheGameTicksInsideIt() {
        MainThread main = new MainThread("test", 50);
        boolean[] sawEarly = {false};
        CompletableFuture<Object> f = main.submit(() -> {
            MainThread.replyEarlyIfBlocked(() -> "early", null);
            main.drain(); // what a world load does: tick the game (and drain the queue) from inside the click
            sawEarly[0] = true;
            return "late";
        });
        main.drain();
        assertTrue(sawEarly[0]);
        assertEquals("early", f.join());
    }

    @Test
    void earlyReplyIsUnusedWhenTheTaskReturnsNormally() {
        MainThread main = new MainThread("test", 50);
        CompletableFuture<Object> f = main.submit(() -> {
            MainThread.replyEarlyIfBlocked(() -> "early", null);
            return "normal";
        });
        main.drain();
        assertEquals("normal", f.join());
    }

    @Test
    void taskRunInsideABlockedOneKeepsItsOwnResult() {
        MainThread main = new MainThread("test", 50);
        CompletableFuture<?>[] inner = {null};
        CompletableFuture<Object> outer = main.submit(() -> {
            MainThread.replyEarlyIfBlocked(() -> "early", null);
            inner[0] = main.submit(() -> "inner"); // a request that arrives during the load
            main.drain();
            return "late";
        });
        main.drain();
        assertEquals("early", outer.join());
        assertEquals("inner", inner[0].join());
    }

    @Test
    void gameLoopTaskRunInsideABlockingWaitRepliesEarly() {
        MainThread main = new MainThread("test", 50);
        java.util.ArrayDeque<Runnable> gameLoop = new java.util.ArrayDeque<>();
        CompletableFuture<Object> f = main.submit(() -> {
            MainThread.replyEarlyIfBlocked(() -> "early", gameLoop::add);
            gameLoop.poll().run(); // a managedBlock-style wait runs the game's queued tasks
            return "late";
        });
        main.drain();
        assertEquals("early", f.join());
    }

    @Test
    void gameLoopTaskAfterTheHandlerReturnedDoesNothing() {
        MainThread main = new MainThread("test", 50);
        java.util.ArrayDeque<Runnable> gameLoop = new java.util.ArrayDeque<>();
        CompletableFuture<Object> f = main.submit(() -> {
            MainThread.replyEarlyIfBlocked(() -> "early", gameLoop::add);
            return "normal";
        });
        main.drain();
        gameLoop.poll().run(); // the next frame
        assertEquals("normal", f.join());
    }
}
