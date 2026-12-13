package dev.ankur.marketplace.ledger.node;

import dev.ankur.marketplace.ledger.InventoryState;
import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs a real 3-node Raft cluster in this JVM and checks the two promises the ledger makes:
 * no confirmed reservation is lost when the leader dies, and stock is never oversold.
 */
class LedgerClusterTest {

    @TempDir
    Path tmp;

    private final List<LedgerNode> nodes = new ArrayList<>();
    private LedgerClient client;

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) client.close();
        for (LedgerNode n : nodes) {
            try { n.close(); } catch (Exception ignored) { }
        }
    }

    @Test
    void survivesLeaderCrashWithoutLosingOrOversellingStock() throws Exception {
        int[] raft = {freePort(), freePort(), freePort()};
        String peers = "n1=127.0.0.1:" + raft[0] + ",n2=127.0.0.1:" + raft[1] + ",n3=127.0.0.1:" + raft[2];
        for (int i = 0; i < 3; i++) {
            nodes.add(LedgerNode.start("n" + (i + 1), peers, tmp.resolve("n" + (i + 1)), freePort()));
        }
        client = new LedgerClient(peers);

        long stock = 300;
        assertThat(client.createSku("SKU-1", stock).isOk()).isTrue();

        int buyers = 32;
        int attemptsPerBuyer = 15; // 480 attempts for 300 units
        Set<String> confirmed = ConcurrentHashMap.newKeySet();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger unavailable = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(buyers);
        for (int b = 0; b < buyers; b++) {
            int buyer = b;
            pool.submit(() -> {
                for (int a = 0; a < attemptsPerBuyer; a++) {
                    String id = "order-" + buyer + "-" + a;
                    try {
                        LedgerResponse r = client.reserve(id, "SKU-1", 1);
                        if (r.isOk()) confirmed.add(id);
                        else rejected.incrementAndGet();
                    } catch (RuntimeException e) {
                        unavailable.incrementAndGet();
                    }
                }
            });
        }

        // Kill the leader while buyers are mid-flight.
        Thread.sleep(300);
        LedgerNode leader = awaitLeader();
        leader.close();
        nodes.remove(leader);

        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        InventoryState.SkuStats stats = client.stats("SKU-1").stats();
        // Never oversold.
        assertThat(stats.available()).isNotNegative();
        assertThat(stats.available() + stats.reserved() + stats.committed()).isEqualTo(stock);
        // Every reservation the client was told succeeded is still on the ledger after failover.
        for (String id : confirmed) {
            assertThat(client.reservation(id).reservation().status())
                    .as("reservation %s", id)
                    .isEqualTo(InventoryState.Status.RESERVED);
        }
        // The ledger holds no reservations the client did not hear about (none lost, none extra),
        // except ones whose reply was lost in the crash; those show up as "unavailable".
        assertThat(stats.reserved()).isBetween((long) confirmed.size(), (long) confirmed.size() + unavailable.get());
    }

    @Test
    void restartedNodeCatchesUpFromTheLog() throws Exception {
        int[] raft = {freePort(), freePort(), freePort()};
        String peers = "n1=127.0.0.1:" + raft[0] + ",n2=127.0.0.1:" + raft[1] + ",n3=127.0.0.1:" + raft[2];
        for (int i = 0; i < 3; i++) {
            nodes.add(LedgerNode.start("n" + (i + 1), peers, tmp.resolve("n" + (i + 1)), freePort()));
        }
        client = new LedgerClient(peers);
        client.createSku("SKU-2", 100);

        LedgerNode follower = nodes.stream().filter(n -> !n.isLeader()).findFirst().orElseThrow();
        String followerId = follower.id();
        follower.close();
        nodes.remove(follower);

        for (int i = 0; i < 20; i++) client.reserve("r" + i, "SKU-2", 1);

        LedgerNode restarted = LedgerNode.start(followerId, peers, tmp.resolve(followerId), freePort());
        nodes.add(restarted);
        long target = nodes.stream().filter(LedgerNode::isLeader).findFirst().orElseThrow().lastAppliedIndex();
        long deadline = System.currentTimeMillis() + 15_000;
        while (restarted.lastAppliedIndex() < target && System.currentTimeMillis() < deadline) Thread.sleep(100);
        assertThat(restarted.lastAppliedIndex()).isGreaterThanOrEqualTo(target);
        assertThat(client.stats("SKU-2").stats().available()).isEqualTo(80);
    }

    private LedgerNode awaitLeader() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            for (LedgerNode n : nodes) if (n.isLeader()) return n;
            Thread.sleep(50);
        }
        throw new AssertionError("no leader elected");
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
