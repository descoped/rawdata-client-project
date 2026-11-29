package io.descoped.rawdata.bridge;

/**
 * A frame or message that breaks the bridge protocol: the peer is not a rawdata bridge, or not one of this version.
 * The connection cannot go on after it.
 */
final class ProtocolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    ProtocolException(String message) {
        super(message);
    }
}
