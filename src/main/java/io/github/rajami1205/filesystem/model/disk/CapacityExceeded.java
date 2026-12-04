package io.github.rajami1205.filesystem.model.disk;

/** A valid request that does not fit in free blocks, a fixed table or the transaction budget. */
public final class CapacityExceeded extends IllegalArgumentException {
    public CapacityExceeded(String message) {
        super(message);
    }
}
