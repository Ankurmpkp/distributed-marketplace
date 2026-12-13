package dev.ankur.marketplace.ledger;

import org.apache.ratis.client.RaftClient;
import org.apache.ratis.client.RaftClientConfigKeys;
import org.apache.ratis.conf.RaftProperties;
import org.apache.ratis.protocol.Message;
import org.apache.ratis.protocol.RaftClientReply;
import org.apache.ratis.protocol.RaftGroup;
import org.apache.ratis.retry.RetryPolicies;
import org.apache.ratis.RaftConfigKeys;
import org.apache.ratis.rpc.SupportedRpcType;
import org.apache.ratis.thirdparty.com.google.protobuf.ByteString;
import org.apache.ratis.util.TimeDuration;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Thread-safe client for the inventory ledger.
 *
 * <p>A write returns only after the Raft leader has appended the command to a majority of nodes'
 * logs and applied it. If the leader dies, Ratis retries against the new leader; the server-side
 * retry cache plus the idempotent reservation ids mean a retried write is applied at most once.
 */
public class LedgerClient implements Closeable {

    private final RaftClient client;
    private final Duration callTimeout;

    public LedgerClient(String peerSpec) {
        this(LedgerCluster.group(peerSpec), Duration.ofSeconds(10));
    }

    public LedgerClient(RaftGroup group, Duration callTimeout) {
        this.callTimeout = callTimeout;
        RaftProperties props = new RaftProperties();
        RaftConfigKeys.Rpc.setType(props, SupportedRpcType.GRPC);
        RaftClientConfigKeys.Rpc.setRequestTimeout(props, TimeDuration.valueOf(3, TimeUnit.SECONDS));
        this.client = RaftClient.newBuilder()
                .setProperties(props)
                .setRaftGroup(group)
                // Leader elections take a few hundred ms; keep retrying for up to ~8 s.
                .setRetryPolicy(RetryPolicies.retryUpToMaximumCountWithFixedSleep(
                        40, TimeDuration.valueOf(200, TimeUnit.MILLISECONDS)))
                .build();
    }

    public LedgerResponse createSku(String sku, long qty) { return write(LedgerCommand.createSku(sku, qty)); }
    public LedgerResponse addStock(String sku, long qty) { return write(LedgerCommand.addStock(sku, qty)); }
    public LedgerResponse reserve(String id, String sku, long qty) { return write(LedgerCommand.reserve(id, sku, qty)); }
    public LedgerResponse commit(String id) { return write(LedgerCommand.commit(id)); }
    public LedgerResponse release(String id) { return write(LedgerCommand.release(id)); }
    public LedgerResponse stats(String sku) { return read(LedgerCommand.stats(sku)); }
    public LedgerResponse reservation(String id) { return read(LedgerCommand.reservation(id)); }

    public LedgerResponse write(LedgerCommand cmd) {
        if (!cmd.op().isWrite()) throw new IllegalArgumentException(cmd.op() + " is not a write");
        return await(client.async().send(message(cmd)), cmd);
    }

    public LedgerResponse read(LedgerCommand cmd) {
        if (cmd.op().isWrite()) throw new IllegalArgumentException(cmd.op() + " is not a read");
        return await(client.async().sendReadOnly(message(cmd)), cmd);
    }

    private static Message message(LedgerCommand cmd) {
        return Message.valueOf(ByteString.copyFrom(cmd.toBytes()));
    }

    private LedgerResponse await(CompletableFuture<RaftClientReply> future, LedgerCommand cmd) {
        try {
            RaftClientReply reply = future.get(callTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!reply.isSuccess()) {
                throw new LedgerUnavailableException("Ledger rejected " + cmd.op(), reply.getException());
            }
            return LedgerResponse.fromBytes(reply.getMessage().getContent().toByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LedgerUnavailableException("Interrupted during " + cmd.op(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new LedgerUnavailableException("Ledger unavailable during " + cmd.op(), e);
        }
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
