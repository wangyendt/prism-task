// Runs on the audio rendering thread. Outputs remain silent while we copy the
// mono microphone frames to the UI; a connected output keeps the graph alive.
class PrismMicProcessor extends AudioWorkletProcessor {
  process(inputs) {
    const channel = inputs[0]?.[0];
    if (channel?.length) {
      const frame = new Float32Array(channel);
      this.port.postMessage(frame, [frame.buffer]);
    }
    return true;
  }
}
registerProcessor('prism-mic', PrismMicProcessor);
