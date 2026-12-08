package com.cortex.cortex_common.utils;

import java.util.Map;

import org.slf4j.MDC;

import com.cortex.cortex_common.kafka.CompletionTriggerLostException;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import lombok.extern.slf4j.Slf4j;

/**
 * The boundary for fire-and-forget work (ADR-0014). Every task handed to a thread that nobody
 * waits on starts inside {@link #of}. A task whose result is waited for ({@code get()},
 * {@code join()}) must not be wrapped: its failure already travels back to the waiting code, and
 * wrapping it would log the same failure twice.
 *
 * <p>Two jobs, together so no thread can have one without the other: carry the caller's MDC
 * ({@code fileId} and friends) and trace (the current observation) onto the new thread, and make
 * sure a failure ends in one ERROR line with those ids (a WARN for a lost completion trigger)
 * instead of a stack trace on stderr that nothing reads.
 */
@Slf4j
public final class BackgroundTask {

  // Only the trace: other libraries register contexts too (Spring Security its SecurityContext),
  // and carrying those onto background threads is a change nobody asked for.
  // clearMissing: the task runs with exactly the caller's trace, or none. Like the MDC below, nothing
  // a pool thread kept from an earlier task leaks into this one.
  private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder()
      .captureKeyPredicate(ObservationThreadLocalAccessor.KEY::equals)
      .clearMissing(true)
      .build();

  private BackgroundTask() {
  }

  /**
   * The work a background task does. Unlike {@link Runnable}, it may throw checked exceptions: this
   * is the boundary, the one place they are meant to end up, so code below it can let an
   * {@code IOException} or {@code InterruptedException} propagate instead of wrapping it.
   */
  @FunctionalInterface
  public interface Work {
    void run() throws Exception;
  }

  /**
   * @param name what the task is, for the log line — "media job", "upload worker". MDC says which
   *     file; this says which of that file's threads failed.
   * @param task the work. Anything it throws is logged here and goes no further.
   */
  public static Runnable of(String name, Work task) {
    // Captured now, on the caller's thread: by the time the task runs, the caller's MDC may
    // have moved on.
    Map<String, String> callerContext = MDC.getCopyOfContextMap();
    ContextSnapshot callerTrace = SNAPSHOTS.captureAll();

    return () -> {
      Map<String, String> previousContext = MDC.getCopyOfContextMap();
      setContext(callerContext);
      ContextSnapshot.Scope traceScope = callerTrace.setThreadLocals();

      try {
        task.run();
      } catch (Exception e) {
        if (e instanceof InterruptedException) {
          // Put the flag back before anything else, so whatever runs next on this thread can
          // still see that it was asked to stop.
          Thread.currentThread().interrupt();
        }
        if (CompletionTriggerLostException.isIn(e)) {
          // WARN: the work is saved, and the sweep completes the file (ADR-0015).
          log.warn("[{}] lost a completion trigger: the sweep completes the file", name, e);
        } else {
          log.error("[{}] failed", name, e);
        }
      } catch (Error e) {
        // Logged for the ids, then rethrown. An Error (out of memory, stack overflow) means the
        // JVM itself is in trouble; swallowing it would hide that from the thread's own handler.
        // The cost: the JVM prints it a second time, to stderr, without the ids.
        log.error("[{}] failed with an Error", name, e);
        throw e;
      } finally {
        // Closed here, not by try-with-resources: that would close it before the catch blocks,
        // and the ERROR line would lose the trace id.
        traceScope.close();
        // Restored, not cleared: if the task ever runs on the caller's own thread (a
        // caller-runs rejection policy), clearing would wipe the caller's ids.
        setContext(previousContext);
      }
    };
  }

  private static void setContext(Map<String, String> context) {
    if (context == null) {
      MDC.clear();
    } else {
      MDC.setContextMap(context);
    }
  }
}
