package dev.ankur.marketplace.ledger.node;

import dev.ankur.marketplace.ledger.InventoryState;
import dev.ankur.marketplace.ledger.LedgerCommand;
import dev.ankur.marketplace.ledger.LedgerResponse;
import org.apache.ratis.proto.RaftProtos.LogEntryProto;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftGroupId;
import org.apache.ratis.server.RaftServer;
import org.apache.ratis.server.protocol.TermIndex;
import org.apache.ratis.server.storage.RaftStorage;
import org.apache.ratis.statemachine.StateMachineStorage;
import org.apache.ratis.statemachine.TransactionContext;
import org.apache.ratis.statemachine.impl.BaseStateMachine;
import org.apache.ratis.statemachine.impl.SimpleStateMachineStorage;
import org.apache.ratis.statemachine.impl.SingleFileSnapshotInfo;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;

/**
 * Raft state machine for the inventory ledger.
 *
 * <p>Ratis calls {@link #applyTransaction} only for entries that a majority of nodes have
 * persisted, in log order, on every node. That is what makes a confirmed reservation survive the
 * loss of any single node.
 */
public class InventoryStateMachine extends BaseStateMachine {

    private static final Logger log = LoggerFactory.getLogger(InventoryStateMachine.class);

    private final InventoryState state = new InventoryState();
    private final SimpleStateMachineStorage storage = new SimpleStateMachineStorage();

    @Override
    public void initialize(RaftServer server, RaftGroupId groupId, RaftStorage raftStorage) throws IOException {
        super.initialize(server, groupId, raftStorage);
        storage.init(raftStorage);
        loadSnapshot(storage.getLatestSnapshot());
    }

    @Override
    public void reinitialize() throws IOException {
        loadSnapshot(storage.getLatestSnapshot());
    }

    @Override
    public StateMachineStorage getStateMachineStorage() {
        return storage;
    }

    @Override
    public CompletableFuture<Message> applyTransaction(TransactionContext trx) {
        LogEntryProto entry = trx.getLogEntry();
        LedgerCommand cmd = LedgerCommand.fromBytes(entry.getStateMachineLogEntry().getLogData().toByteArray());
        LedgerResponse response;
        synchronized (state) {
            response = state.apply(cmd);
            updateLastAppliedTermIndex(entry.getTerm(), entry.getIndex());
        }
        return CompletableFuture.completedFuture(Message.valueOf(ByteString.copyFrom(response.toBytes())));
    }

    @Override
    public CompletableFuture<Message> query(Message request) {
        try {
            LedgerCommand cmd = LedgerCommand.fromBytes(request.getContent().toByteArray());
            LedgerResponse response = state.query(cmd);
            return CompletableFuture.completedFuture(Message.valueOf(ByteString.copyFrom(response.toBytes())));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public long takeSnapshot() throws IOException {
        synchronized (state) {
            TermIndex last = getLastAppliedTermIndex();
            if (last == null || last.getIndex() < 0) return RaftLog_INVALID;
            File file = storage.getSnapshotFile(last.getTerm(), last.getIndex());
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp.toPath())))) {
                state.writeTo(out);
            }
            Files.move(tmp.toPath(), file.toPath());
            log.info("Snapshot written at {}", last);
            return last.getIndex();
        }
    }

    private static final long RaftLog_INVALID = -1;

    private void loadSnapshot(SingleFileSnapshotInfo snapshot) throws IOException {
        if (snapshot == null) return;
        File file = snapshot.getFile().getPath().toFile();
        if (!file.exists()) return;
        TermIndex ti = SimpleStateMachineStorage.getTermIndexFromSnapshotFile(file);
        synchronized (state) {
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file.toPath())))) {
                state.readFrom(in);
            }
            setLastAppliedTermIndex(ti);
        }
        log.info("Loaded snapshot {}", ti);
    }
}
