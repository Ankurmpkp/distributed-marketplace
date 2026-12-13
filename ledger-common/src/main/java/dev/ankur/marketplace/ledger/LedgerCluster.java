package dev.ankur.marketplace.ledger;

import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.protocol.RaftPeer;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Shared description of the ledger's Raft group. */
public final class LedgerCluster {

    /** Fixed id so every node and client agree on which Raft group they belong to. */
    public static final RaftGroupId GROUP_ID =
            RaftGroupId.valueOf(UUID.fromString("6d61726b-6574-706c-6163-656c65646765"));

    private LedgerCluster() {}

    /**
     * Parses {@code n1=host1:9871,n2=host2:9871,n3=host3:9871}.
     */
    public static List<RaftPeer> parsePeers(String spec) {
        List<RaftPeer> peers = new ArrayList<>();
        for (String part : spec.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) throw new IllegalArgumentException("Bad peer spec: " + part);
            peers.add(RaftPeer.newBuilder().setId(kv[0]).setAddress(kv[1]).build());
        }
        return peers;
    }

    public static RaftGroup group(String spec) {
        return RaftGroup.valueOf(GROUP_ID, parsePeers(spec));
    }
}
