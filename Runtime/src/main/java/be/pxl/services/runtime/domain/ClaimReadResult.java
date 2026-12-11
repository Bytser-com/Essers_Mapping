package be.pxl.services.runtime.domain;

import java.util.Arrays;
import java.util.Objects;

import be.pxl.services.runtime.exception.InterfacePayloadTooLargeException;
import be.pxl.services.runtime.exception.RuntimeStorageException;

/**
 * Outcome of an atomic single-session claim-and-read operation on {@code sftp-runtime}.
 */
public sealed interface ClaimReadResult
        permits ClaimReadResult.AlreadyClaimed,
                ClaimReadResult.Ready,
                ClaimReadResult.PayloadTooLarge,
                ClaimReadResult.TransientReadFailure {

    static AlreadyClaimed alreadyClaimed() {
        return AlreadyClaimed.INSTANCE;
    }

    static Ready ready(ClaimedInterface claimed, byte[] payload) {
        return new Ready(claimed, payload);
    }

    static PayloadTooLarge payloadTooLarge(ClaimedInterface claimed, InterfacePayloadTooLargeException failure) {
        return new PayloadTooLarge(claimed, failure);
    }

    static TransientReadFailure transientReadFailure(ClaimedInterface claimed, RuntimeStorageException failure) {
        return new TransientReadFailure(claimed, failure);
    }

    final class AlreadyClaimed implements ClaimReadResult {
        private static final AlreadyClaimed INSTANCE = new AlreadyClaimed();

        private AlreadyClaimed() {
        }
    }

    record Ready(ClaimedInterface claimed, byte[] payload) implements ClaimReadResult {
        public Ready {
            Objects.requireNonNull(claimed, "claimed must not be null");
            payload = payload != null ? payload : new byte[0];
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof Ready(ClaimedInterface otherClaimed, byte[] otherPayload))) {
                return false;
            }
            return claimed.equals(otherClaimed) && Arrays.equals(payload, otherPayload);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(claimed) + Arrays.hashCode(payload);
        }

        @Override
        public String toString() {
            return "Ready[claimed=" + claimed + ", payloadBytes=" + payload.length + "]";
        }
    }

    record PayloadTooLarge(
            ClaimedInterface claimed,
            InterfacePayloadTooLargeException failure
    ) implements ClaimReadResult {
        public PayloadTooLarge {
            Objects.requireNonNull(claimed, "claimed must not be null");
            Objects.requireNonNull(failure, "failure must not be null");
        }
    }

    record TransientReadFailure(
            ClaimedInterface claimed,
            RuntimeStorageException failure
    ) implements ClaimReadResult {
        public TransientReadFailure {
            Objects.requireNonNull(claimed, "claimed must not be null");
            Objects.requireNonNull(failure, "failure must not be null");
        }
    }
}
