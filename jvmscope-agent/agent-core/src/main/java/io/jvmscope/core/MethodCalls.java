package io.jvmscope.core;

import io.jvmscope.proto.v1.MethodCall;
import io.jvmscope.proto.v1.MethodTrace;
import java.util.ArrayList;

/** Index order is entry order even when async children finish before their parent. */
final class MethodCalls {
    static final int LIMIT = 256;
    private final ArrayList<MethodCall.Builder> calls = new ArrayList<>();
    private final long requestStart;
    private volatile boolean truncated;
    private boolean closed;
    long hookNanos;

    MethodCalls(long requestStart) { this.requestStart = requestStart; }

    boolean full() { return truncated; }

    synchronized int begin(int parent, String name, String descriptor, long start) {
        if (closed) return 0;
        if (calls.size() == LIMIT) {
            truncated = true;
            return 0;
        }
        calls.add(MethodCall.newBuilder().setParentId(parent).setMethod(limit(name))
                .setJvmDescriptor(limit(descriptor)).setOffsetMs((start - requestStart) / 1e6).setIncomplete(true));
        hookNanos += System.nanoTime() - start;
        return calls.size();
    }

    synchronized void end(int id, long start, long end, boolean failed) {
        if (closed) return;
        calls.get(id - 1).setDurationMs((end - start) / 1e6).setIncomplete(false).setFailed(failed);
        hookNanos += System.nanoTime() - end;
    }

    synchronized MethodTrace close(long end) {
        closed = true;
        MethodTrace.Builder tree = MethodTrace.newBuilder().setTruncated(truncated);
        for (MethodCall.Builder call : calls) {
            if (call.getIncomplete())
                call.setDurationMs(Math.max(0, (end - requestStart) / 1e6 - call.getOffsetMs()));
            tree.addCalls(call);
        }
        return tree.build();
    }

    private static String limit(String s) { return s.length() > 512 ? s.substring(0, 512) : s; }
}
