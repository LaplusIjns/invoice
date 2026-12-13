let audioContext: AudioContext | undefined;

export function getScanAudioContext(): AudioContext | undefined {
  return audioContext;
}

export function enableScanSound(): AudioContext | undefined {
  try {
    audioContext ??= new AudioContext();
    if (audioContext.state !== 'running') {
      void audioContext.resume().catch(() => undefined);
    }
    return audioContext;
  } catch {
    return undefined;
  }
}

export function closeScanSound() {
  const audio = audioContext;
  audioContext = undefined;
  if (audio) {
    void audio.close().catch(() => undefined);
  }
}

export function playScanSound() {
  const audio = audioContext;
  if (!audio || audio.state !== 'running') return;

  const start = audio.currentTime;
  const end = start + 0.24;
  const note = audio.createOscillator();
  const volume = audio.createGain();
  note.frequency.setValueAtTime(880, start);
  volume.gain.setValueAtTime(0, start);
  volume.gain.linearRampToValueAtTime(1, start + 0.02);
  volume.gain.setValueAtTime(1, end - 0.04);
  volume.gain.linearRampToValueAtTime(0, end);
  note.connect(volume).connect(audio.destination);
  note.onended = () => {
    note.disconnect();
    volume.disconnect();
  };
  note.start(start);
  note.stop(end);
}
