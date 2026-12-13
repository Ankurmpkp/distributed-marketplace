package dev.ankur.marketplace.ledger.node;

import com.sun.net.httpserver.HttpServer;
import dev.ankur.marketplace.ledger.LedgerCluster;
import org.apache.ratis.RaftConfigKeys;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.grpc.GrpcConfigKeys;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.protocol.RaftPeer;
import org.apache.ratis.protocol.RaftPeerId;
import org.apache.ratis.rpc.SupportedRpcType;
import org.apache.ratis.server.DivisionInfo;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.RaftServerConfigKeys;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.util.TimeDuration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Starts one ledger node: a Ratis Raft server plus a tiny HTTP status endpoint used by health
 * checks and by the chaos test to find the current leader.
 *
 * <p>Configured with environment variables:
 * <pre>
 *   NODE_ID      n1
 *   PEERS        n1=ledger-1:9871,n2=ledger-2:9871,n3=ledger-3:9871
 *   DATA_DIR     /data
 *   STATUS_PORT  8080
 * </pre>
 */
public final class LedgerNode implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(LedgerNode.class);

    private final RaftServer server;
    private final HttpServer status;
    private final String id;

    private LedgerNode(RaftServer server, HttpServer status, String id) {
        this.server = server;
        this.status = status;
        this.id = id;
    }

    public static LedgerNode start(String nodeId, String peerSpec, Path dataDir, int statusPort) throws IOException {
        RaftGroup group = LedgerCluster.group(peerSpec);
        RaftPeer me = group.getPeer(RaftPeerId.valueOf(nodeId));
        if (me == null) throw new IllegalArgumentException(nodeId + " is not in PEERS");
        int raftPort = Integer.parseInt(me.getAddress().substring(me.getAddress().lastIndexOf(':') + 1));

        RaftProperties props = new RaftProperties();
        RaftConfigKeys.Rpc.setType(props, SupportedRpcType.GRPC);
        GrpcConfigKeys.Server.setPort(props, raftPort);
        RaftServerConfigKeys.setStorageDir(props, List.of(dataDir.toFile()));
        // Reads go to the leader, which confirms with a majority that it is still leader first.
        RaftServerConfigKeys.Read.setOption(props, RaftServerConfigKeys.Read.Option.LINEARIZABLE);
        // fsync the Raft log before acknowledging an append: an acknowledged write is on disk.
        RaftServerConfigKeys.Log.setUnsafeFlushEnabled(props, false);
        // Election timeout. A leader is replaced within roughly this window after it dies.
        RaftServerConfigKeys.Rpc.setTimeoutMin(props, TimeDuration.valueOf(400, TimeUnit.MILLISECONDS));
        RaftServerConfigKeys.Rpc.setTimeoutMax(props, TimeDuration.valueOf(800, TimeUnit.MILLISECONDS));
        // Snapshot so a restarted node does not replay the whole log.
        RaftServerConfigKeys.Snapshot.setAutoTriggerEnabled(props, true);
        RaftServerConfigKeys.Snapshot.setAutoTriggerThreshold(props, 50_000);

        RaftServer server = RaftServer.newBuilder()
                .setServerId(me.getId())
                .setGroup(group)
                .setProperties(props)
                .setStateMachine(new InventoryStateMachine())
                .setOption(RaftStorage.StartupOption.RECOVER)
                .build();
        server.start();

        HttpServer http = HttpServer.create(new InetSocketAddress(statusPort), 0);
        LedgerNode node = new LedgerNode(server, http, nodeId);
        http.createContext("/status", ex -> {
            byte[] body = node.statusJson().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(body); }
        });
        http.start();
        log.info("Ledger node {} started: raft port {}, status port {}", nodeId, raftPort, statusPort);
        return node;
    }

    public boolean isLeader() {
        try {
            return server.getDivision(LedgerCluster.GROUP_ID).getInfo().isLeader();
        } catch (IOException e) {
            return false;
        }
    }

    public String id() {
        return id;
    }

    public long lastAppliedIndex() throws IOException {
        return server.getDivision(LedgerCluster.GROUP_ID).getInfo().getLastAppliedIndex();
    }

    String statusJson() {
        try {
            DivisionInfo info = server.getDivision(LedgerCluster.GROUP_ID).getInfo();
            RaftPeerId leader = info.getLeaderId();
            return "{\"id\":\"" + id + "\",\"role\":\"" + info.getCurrentRole() + "\",\"leader\":"
                    + (leader == null ? "null" : "\"" + leader + "\"") + ",\"term\":" + info.getCurrentTerm()
                    + ",\"lastApplied\":" + info.getLastAppliedIndex() + "}";
        } catch (IOException e) {
            return "{\"id\":\"" + id + "\",\"role\":\"UNKNOWN\"}";
        }
    }

    @Override
    public void close() throws IOException {
        status.stop(0);
        server.close();
    }

    public static void main(String[] args) throws Exception {
        String nodeId = env("NODE_ID", null);
        String peers = env("PEERS", null);
        Path dataDir = Path.of(env("DATA_DIR", "/data"));
        int statusPort = Integer.parseInt(env("STATUS_PORT", "8080"));
        LedgerNode node = start(nodeId, peers, dataDir, statusPort);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { node.close(); } catch (IOException ignored) { }
        }));
        Thread.currentThread().join();
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            if (def == null) throw new IllegalStateException("Missing env " + key);
            return def;
        }
        return v;
    }
}
