package io.github.externalvnc.repo.manager.rfb;

import io.github.externalvnc.common.BusinessException;
import io.github.externalvnc.common.BusinessException.Code;
import io.github.externalvnc.common.DisplaySwitchCommand;
import io.github.externalvnc.common.FramePipelineProgress;
import io.github.externalvnc.common.OperationIdentity;
import io.github.externalvnc.common.OperationIdentity.OperationType;
import io.github.externalvnc.common.OperationIdentity.SessionIdentity;
import io.github.externalvnc.common.RefreshReason;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Owns SetDisplay writes and the independent wire timeout. Geometry remains reader-owned. */
final class RfbDisplayRequests {
    private final SessionIdentity session;
    private final FramePipelineProgress pipeline;
    private final LongSupplier generation;
    private final Object writeLock;
    private final Supplier<DataOutputStream> output;
    private final Predicate<Long> allowed;
    private final Predicate<RfbClient.OutboundTask> enqueue;
    private final ScheduledExecutorService timers;
    private final Consumer<BusinessException> finish;
    private final FramebufferRequestCoordinator refresh;
    private final AtomicLong directTokens = new AtomicLong();

    RfbDisplayRequests(SessionIdentity session, FramePipelineProgress pipeline, LongSupplier generation,
                       Object writeLock, Supplier<DataOutputStream> output, Predicate<Long> allowed,
                       Predicate<RfbClient.OutboundTask> enqueue, ScheduledExecutorService timers,
                       Consumer<BusinessException> finish, FramebufferRequestCoordinator refresh) {
        this.session = session == null ? new SessionIdentity(0, 0) : session;
        this.pipeline = pipeline;
        this.generation = generation;
        this.writeLock = writeLock;
        this.output = output;
        this.allowed = allowed;
        this.enqueue = enqueue;
        this.timers = timers;
        this.finish = finish;
        this.refresh = refresh;
    }

    boolean submitDirect(Long target) {
        var identity = new OperationIdentity(session, new OperationIdentity.FrameIdentity(generation.getAsLong(), 0),
                null, directTokens.incrementAndGet(), OperationType.DISPLAY_SCOPE_SWITCH);
        return submit(new DisplaySwitchCommand(identity, target, System.nanoTime()));
    }

    boolean submit(DisplaySwitchCommand command) {
        return allowed.test(command.displayId()) && enqueue.test(() -> send(command));
    }

    private void send(DisplaySwitchCommand command) throws IOException {
        boolean flushed;
        synchronized (writeLock) {
            if (!allowed.test(command.displayId())) {
                command.cancelQueued();
                return;
            }
            if (!command.claim(session, generation.getAsLong(), pipeline.snapshot().outputGeneration(),
                    System.nanoTime())) return;
            flushed = write(command);
        }
        if (!flushed) {
            finish.accept(new BusinessException(Code.TRANSPORT_STALLED));
            return;
        }
        long submitted = command.identity().frame().frameGeneration();
        if (generation.getAsLong() == submitted) refresh.offer(RefreshReason.DISPLAY_SELECTION, submitted);
    }

    private boolean write(DisplaySwitchCommand command) throws IOException {
        var deadline = timers.schedule(() -> {
            if (command.sendUncertain()) finish.accept(new BusinessException(Code.TRANSPORT_STALLED));
        }, DisplaySwitchCommand.SEND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try {
            AppleDisplayProtocol.writeSetDisplay(output.get(), command.displayId());
            return command.flushed(System.nanoTime());
        } catch (IOException error) {
            command.sendUncertain();
            throw error;
        } finally {
            deadline.cancel(false);
        }
    }
}
