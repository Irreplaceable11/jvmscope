package io.jvmscope.core;

import io.jvmscope.proto.v1.EndpointStat;
import io.jvmscope.proto.v1.ReportBatch;
import io.jvmscope.proto.v1.RequestRecord;
import java.util.concurrent.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class RequestWindowTest {
    @Test public void overflowPreservesTotalsAndClearsOnRotation() {
        RequestWindow window = new RequestWindow();
        RequestRecord item = RequestRecord.newBuilder().setStatus(200).build();
        for (int i = 0; i < 202; i++)
            window.add("GET", "/"+i, i == 0 ? 1 : 11000, i == 0 ? 404 : 500,
                    false, 1, item, item.getSerializedSize());
        ReportBatch.Builder b = ReportBatch.newBuilder();
        window.drain(b);
        assertEquals(200, b.getRequestsCount());
        assertEquals(2, b.getDroppedRequests());
        assertEquals(1, b.getEndpoints(0).getBuckets(0));
        assertEquals(1, b.getEndpoints(0).getClientErrorCount());
        EndpointStat overflow = b.getEndpoints(1);
        assertEquals("__other__", overflow.getRoute());
        assertEquals(201, overflow.getBuckets(12));
        assertEquals(201, overflow.getErrorCount());
        ReportBatch.Builder empty = ReportBatch.newBuilder();
        window.drain(empty);
        assertEquals(0, empty.getEndpointsCount());
        assertEquals(0, empty.getDroppedRequests());
    }

    @Test public void rotationCountsEachCompletionOnce() throws Exception {
        RequestWindow window = new RequestWindow();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int i = 0; i < 4; i++) pool.submit(() -> {
                for (int j = 0; j < 1000; j++) window.add("GET", "/", 10, 200, false, 100, null, 0);
            });
            pool.shutdown();
            long sum = 0;
            do {
                ReportBatch.Builder b = ReportBatch.newBuilder();
                window.drain(b);
                for (EndpointStat e : b.getEndpointsList()) sum += e.getBuckets(2);
            } while (!pool.awaitTermination(1, TimeUnit.MILLISECONDS));
            ReportBatch.Builder remaining = ReportBatch.newBuilder();
            window.drain(remaining);
            for (EndpointStat e : remaining.getEndpointsList()) sum += e.getBuckets(2);
            assertEquals(4000, sum);
        } finally { pool.shutdownNow(); }
    }
}
