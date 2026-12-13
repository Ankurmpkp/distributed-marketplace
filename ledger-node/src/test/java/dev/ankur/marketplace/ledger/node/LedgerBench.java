package dev.ankur.marketplace.ledger.node;

import dev.ankur.marketplace.ledger.LedgerClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Throughput of the ledger on its own (no HTTP, no database). Skipped unless -Dbench is set:
 * <pre>mvn -pl ledger-node test -Dtest=LedgerBench -Dbench=1 [-Dclients=N] [-Dpeers=n1=host:port,...]</pre>
 */
class LedgerBench {
    @TempDir Path tmp;

    @Test
    void bench() throws Exception {
        if (System.getProperty("bench") == null) return;
        int[] p = {port(), port(), port()};
        String peers = "n1=127.0.0.1:" + p[0] + ",n2=127.0.0.1:" + p[1] + ",n3=127.0.0.1:" + p[2];
        List<LedgerNode> nodes = new ArrayList<>();
        if (System.getProperty("peers") != null) peers = System.getProperty("peers");
        else for (int i = 0; i < 3; i++) nodes.add(LedgerNode.start("n" + (i + 1), peers, tmp.resolve("n" + i), port()));
        int clients = Integer.getInteger("clients", 1);
        List<LedgerClient> cs = new ArrayList<>();
        for (int i = 0; i < clients; i++) cs.add(new LedgerClient(peers));
        cs.get(0).createSku("S", 10_000_000);
        for (int threads : new int[]{1, 10, 50}) {
            AtomicInteger n = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            long end = System.currentTimeMillis() + 5000;
            for (int t = 0; t < threads; t++) {
                int tt = t;
                pool.submit(() -> { while (System.currentTimeMillis() < end) { cs.get(tt % clients).reserve(UUID(), "S", 1); n.incrementAndGet(); } });
            }
            pool.shutdown(); pool.awaitTermination(30, TimeUnit.SECONDS);
            System.out.println("BENCH clients=" + clients + " threads=" + threads + " ops/s=" + n.get() / 5);
        }
        for (var c : cs) c.close();
        for (var x : nodes) x.close();
    }
    static String UUID() { return java.util.UUID.randomUUID().toString(); }
    static int port() throws Exception { try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); } }
}
