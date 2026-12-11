package com.cloudwebrtc.webrtc;

import org.webrtc.DataChannel;

import java.util.HashMap;
import java.util.Map;

import io.flutter.plugin.common.BinaryMessenger;
import io.flutter.plugin.common.EventChannel;

/**
 * Observer for WebRTC DataChannel events.
 *
 * Optimized in Test 2.2 to use DataChannelEventDispatcher for:
 * - Background preprocessing of messages (off main thread)
 * - Batched delivery to reduce main looper pressure
 * - Non-blocking WebRTC callbacks (immediate return)
 */
class DataChannelObserver implements DataChannel.Observer, EventChannel.StreamHandler {

    private final String flutterId;
    private final DataChannel dataChannel;

    private final EventChannel eventChannel;
    // Event dispatcher handles background processing and batched main thread delivery
    private final DataChannelEventDispatcher dispatcher = new DataChannelEventDispatcher();

    // Native-side threshold filtering: only dispatch buffered-amount events
    // when the buffered amount crosses below this threshold (matching Web API behavior).
    // -1 means "not set" — all events are dispatched (backwards compatible).
    private volatile long bufferLowThreshold = -1;
    private volatile long lastBufferedAmount = 0;
    private volatile boolean disposed = false;

    void setBufferedAmountLowThreshold(long threshold) {
        this.bufferLowThreshold = threshold;
    }

    DataChannelObserver(BinaryMessenger messenger, String peerConnectionId, String flutterId,
                        DataChannel dataChannel) {
        this.flutterId = flutterId;
        this.dataChannel = dataChannel;
        // Constructed without a task queue on purpose: onListen and onCancel must
        // run on the main thread, because the dispatcher pairs its sink check with
        // a queue fallback and relies on the looper to order the two against
        // delivery. A background task queue here reintroduces that race.
        eventChannel =
                new EventChannel(messenger, "FlutterWebRTC/dataChannelEvent" + peerConnectionId + flutterId);
        eventChannel.setStreamHandler(this);
    }

    /**
     * Stops delivering events for this data channel and releases everything that
     * keeps this observer alive. The binary messenger holds on to a stream
     * handler until it is cleared, so without this the observer and the data
     * channel it points at stay alive for the whole life of the process. The
     * native observer is unregistered first so that the JNI adapter holding a
     * global reference to this object is destroyed too. Calling this more than
     * once does nothing.
     *
     * <p>Must be called while the data channel is still valid, so before
     * DataChannel.dispose().
     */
    void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        dataChannel.unregisterObserver();
        eventChannel.setStreamHandler(null);
        dispatcher.dispose();
    }

    private String dataChannelStateString(DataChannel.State dataChannelState) {
        switch (dataChannelState) {
            case CONNECTING:
                return "connecting";
            case OPEN:
                return "open";
            case CLOSING:
                return "closing";
            case CLOSED:
                return "closed";
        }
        return "";
    }

    @Override
    public void onListen(Object o, EventChannel.EventSink sink) {
        // Set the sink on the dispatcher - it handles queued event flushing
        dispatcher.setEventSink(sink);
    }

    @Override
    public void onCancel(Object o) {
        dispatcher.clearEventSink();
    }

    @Override
    public void onBufferedAmountChange(long amount) {
        long buffered = dataChannel.bufferedAmount();
        long threshold = bufferLowThreshold;

        boolean shouldDispatch;
        if (threshold < 0) {
            // No threshold set — dispatch all events (backwards compatible)
            shouldDispatch = true;
        } else {
            // Only dispatch when crossing below the threshold
            shouldDispatch = lastBufferedAmount >= threshold && buffered < threshold;
        }
        lastBufferedAmount = buffered;

        if (!shouldDispatch) return;

        Map<String, Object> params = new HashMap<>();
        params.put("event", "dataChannelBufferedAmountChange");
        params.put("id", dataChannel.id());
        params.put("bufferedAmount", buffered);
        params.put("changedAmount", amount);
        dispatcher.dispatchEvent(params);
    }

    @Override
    public void onStateChange() {
        // Build event map and dispatch through the batching system
        Map<String, Object> params = new HashMap<>();
        params.put("event", "dataChannelStateChanged");
        params.put("id", dataChannel.id());
        params.put("state", dataChannelStateString(dataChannel.state()));
        dispatcher.dispatchEvent(params);
    }

    @Override
    public void onMessage(DataChannel.Buffer buffer) {
        // Dispatch to background thread for processing + batched delivery
        // This returns immediately - does not block the WebRTC thread
        dispatcher.dispatchMessage(buffer, dataChannel.id());
    }
}
