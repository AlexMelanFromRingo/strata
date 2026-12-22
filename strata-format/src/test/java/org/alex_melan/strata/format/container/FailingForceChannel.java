package org.alex_melan.strata.format.container;

import java.io.IOException;
import java.nio.channels.FileChannel;

/** A channel whose {@code force} throws. */
public final class FailingForceChannel extends ForwardingChannel {

    private final IOException failure;

    public FailingForceChannel(FileChannel delegate, IOException failure) {
        super(delegate);
        this.failure = failure;
    }

    @Override
    public void force(boolean metaData) throws IOException {
        throw failure;
    }
}
