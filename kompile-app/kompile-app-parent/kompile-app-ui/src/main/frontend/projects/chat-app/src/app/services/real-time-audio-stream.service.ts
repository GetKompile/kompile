import { Injectable } from '@angular/core';
import { BehaviorSubject } from 'rxjs';

export type VoicePlaybackEngine = 'kokoro' | 'piper' | 'custom';
export type VoiceExecutionMode = 'auto' | 'local' | 'peer' | 'staging';

export interface VoicePeerOption {
  name: string;
  address: string;
  allowModels: boolean;
}

export interface VoiceModelOption {
  id: string;
  label: string;
  engine: VoicePlaybackEngine;
  defaultVoice: string;
  sampleRateHz: number;
  installed: boolean;
  preset: boolean;
}

export interface VoicePlaybackStatus {
  configured: boolean;
  stagingUrl: string;
  streamPath: string;
  formats: string[];
  executionModes: VoiceExecutionMode[];
  requiresLocalRuntime: boolean;
  localRuntimeInstalled: boolean;
  stagingReachable: boolean;
  peerAvailable: boolean;
  peers: VoicePeerOption[];
  ready: boolean;
  installCommand: string;
  sourcesRoute: string;
  setupMessage: string;
  engines: string[];
  kokoroVoices: string[];
  models: VoiceModelOption[];
}

export interface VoicePlaybackSettings {
  /** Strictly opt-in; defaults to false until the user activates voice playback. */
  enabled: boolean;
  executionMode: VoiceExecutionMode;
  peer: string;
  engine: VoicePlaybackEngine;
  model: string;
  voice: string;
  speed: number;
  autoPlay: boolean;
}

export interface RealTimeAudioStreamOptions {
  executionMode?: VoiceExecutionMode;
  peer?: string;
  model?: string;
  voice?: string;
  language?: string;
  speed?: number;
  sampleRate?: number;
  isPhonemes?: boolean;
  stagingUrl?: string;
  endpointPath?: string;
}

export const VOICE_PLAYBACK_STORAGE_KEY = 'kompile.web.voicePlayback.v1';

export const DEFAULT_KOKORO_VOICES: readonly string[] = [
  'af_heart',
  'af_bella',
  'am_adam',
  'am_michael',
  'bf_emma',
  'bm_george',
];

export const DEFAULT_VOICE_MODELS: readonly VoiceModelOption[] = [
  {
    id: 'kokoro-82m-v1.0-int8',
    label: 'Kokoro-82M v1.0 (INT8, recommended)',
    engine: 'kokoro',
    defaultVoice: 'af_heart',
    sampleRateHz: 24000,
    installed: false,
    preset: true,
  },
  {
    id: 'kokoro-82m-v1.0-fp16',
    label: 'Kokoro-82M v1.0 (FP16)',
    engine: 'kokoro',
    defaultVoice: 'af_heart',
    sampleRateHz: 24000,
    installed: false,
    preset: true,
  },
  {
    id: 'kokoro-82m-v1.0-fp32',
    label: 'Kokoro-82M v1.0 (FP32)',
    engine: 'kokoro',
    defaultVoice: 'af_heart',
    sampleRateHz: 24000,
    installed: false,
    preset: true,
  },
  {
    id: 'piper-en-us-lessac-medium',
    label: 'Piper en-US Lessac (Medium)',
    engine: 'piper',
    defaultVoice: '',
    sampleRateHz: 22050,
    installed: false,
    preset: true,
  },
  {
    id: 'piper-en-us-amy-low',
    label: 'Piper en-US Amy (Low, fast)',
    engine: 'piper',
    defaultVoice: '',
    sampleRateHz: 16000,
    installed: false,
    preset: true,
  },
  {
    id: 'piper-en-us-libritts-r-medium',
    label: 'Piper en-US LibriTTS-R (Multi-speaker)',
    engine: 'piper',
    defaultVoice: '',
    sampleRateHz: 22050,
    installed: false,
    preset: true,
  },
];

export const DEFAULT_VOICE_PLAYBACK_SETTINGS: Readonly<VoicePlaybackSettings> = {
  enabled: false,
  executionMode: 'auto',
  peer: '',
  engine: 'kokoro',
  model: 'kokoro-82m-v1.0-int8',
  voice: 'af_heart',
  speed: 1.0,
  autoPlay: false,
};

/**
 * Browser real-time PCM16LE audio streaming client & optional Piper/Kokoro voice playback
 * settings store for the Kompile Web Chat Harness.
 *
 * Streams raw chunked `pcm_s16le` bytes from `POST /api/agents/chat/audio/stream`
 * (proxied to Model Staging `/v1/audio/speech`) via Fetch `ReadableStream` and schedules
 * gapless playback buffers on the Web Audio API `AudioContext` as each chunk arrives.
 */
@Injectable({ providedIn: 'root' })
export class RealTimeAudioStreamService {
  private readonly defaultEndpoint = '/api/agents/chat/audio/stream';
  private readonly statusEndpoint = '/api/agents/chat/audio/status';

  private audioCtx: AudioContext | null = null;
  private abortController: AbortController | null = null;
  private activeSources: AudioBufferSourceNode[] = [];
  private nextPlayTime = 0;

  readonly speakingId$ = new BehaviorSubject<string | null>(null);
  readonly error$ = new BehaviorSubject<string | null>(null);
  readonly settings$ = new BehaviorSubject<VoicePlaybackSettings>(this.loadPersistedSettings());
  readonly status$ = new BehaviorSubject<VoicePlaybackStatus | null>(null);
  readonly statusLoading$ = new BehaviorSubject<boolean>(false);

  get currentSpeakingId(): string | null {
    return this.speakingId$.value;
  }

  get settings(): VoicePlaybackSettings {
    return this.settings$.value;
  }

  get enabled(): boolean {
    return this.settings$.value.enabled;
  }

  get status(): VoicePlaybackStatus | null {
    return this.status$.value;
  }

  isSpeaking(id: string): boolean {
    return this.speakingId$.value === id;
  }

  updateSettings(patch: Partial<VoicePlaybackSettings>): VoicePlaybackSettings {
    const current = this.settings$.value;
    const next: VoicePlaybackSettings = {
      enabled: typeof patch.enabled === 'boolean' ? patch.enabled : current.enabled,
      executionMode: patch.executionMode ?? current.executionMode,
      peer: typeof patch.peer === 'string' ? patch.peer.trim() : current.peer,
      engine: patch.engine ?? current.engine,
      model: typeof patch.model === 'string' ? patch.model.trim() : current.model,
      voice: typeof patch.voice === 'string' ? patch.voice.trim() : current.voice,
      speed: typeof patch.speed === 'number' && Number.isFinite(patch.speed)
        ? Math.min(2.0, Math.max(0.5, patch.speed))
        : current.speed,
      autoPlay: typeof patch.autoPlay === 'boolean' ? patch.autoPlay : current.autoPlay,
    };
    if (!next.enabled && this.currentSpeakingId) {
      this.stop();
    }
    this.settings$.next(next);
    this.persistSettings(next);
    return next;
  }

  setEnabled(enabled: boolean): VoicePlaybackSettings {
    const updated = this.updateSettings({ enabled });
    if (enabled) {
      void this.refreshStatus();
    }
    return updated;
  }

  setEngine(engine: VoicePlaybackEngine): VoicePlaybackSettings {
    const current = this.settings$.value;
    if (engine === 'custom') {
      return this.updateSettings({ engine });
    }
    const candidates = this.getModelsForEngine(engine);
    const currentMatches = candidates.some(m => m.id === current.model);
    const nextModel = currentMatches
      ? current.model
      : (candidates[0]?.id || (engine === 'piper' ? 'piper-en-us-lessac-medium' : 'kokoro-82m-v1.0-int8'));
    const nextVoice = engine === 'kokoro'
      ? (current.voice || 'af_heart')
      : (engine === 'piper' && DEFAULT_KOKORO_VOICES.includes(current.voice) ? '' : current.voice);
    return this.updateSettings({ engine, model: nextModel, voice: nextVoice });
  }

  resetSettings(): void {
    this.stop();
    const defaults: VoicePlaybackSettings = { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
    this.settings$.next(defaults);
    this.status$.next(null);
    this.error$.next(null);
    try {
      if (typeof localStorage !== 'undefined') {
        localStorage.removeItem(VOICE_PLAYBACK_STORAGE_KEY);
      }
    } catch {
      // ignore storage errors
    }
  }

  getAvailableModels(): VoiceModelOption[] {
    const live = this.status$.value?.models;
    if (live && live.length > 0) {
      return live;
    }
    return [...DEFAULT_VOICE_MODELS];
  }

  getModelsForEngine(engine: VoicePlaybackEngine): VoiceModelOption[] {
    const all = this.getAvailableModels();
    if (engine === 'custom') {
      return all;
    }
    return all.filter(m => m.engine === engine);
  }

  getKokoroVoices(): string[] {
    const live = this.status$.value?.kokoroVoices;
    if (live && live.length > 0) {
      return live;
    }
    return [...DEFAULT_KOKORO_VOICES];
  }

  async refreshStatus(): Promise<VoicePlaybackStatus | null> {
    this.statusLoading$.next(true);
    try {
      const response = await fetch(this.statusEndpoint, {
        method: 'GET',
        headers: { Accept: 'application/json' },
      });
      if (!response.ok) {
        return this.status$.value;
      }
      const data = await response.json();
      const parsed: VoicePlaybackStatus = {
        configured: Boolean(data?.configured),
        stagingUrl: typeof data?.stagingUrl === 'string' ? data.stagingUrl : '',
        streamPath: typeof data?.streamPath === 'string' ? data.streamPath : this.defaultEndpoint,
        formats: Array.isArray(data?.formats) ? data.formats : ['pcm', 'sse'],
        executionModes: Array.isArray(data?.executionModes) && data.executionModes.length > 0
          ? data.executionModes
          : ['auto', 'local', 'peer', 'staging'],
        requiresLocalRuntime: data?.requiresLocalRuntime !== false,
        localRuntimeInstalled: Boolean(data?.localRuntimeInstalled),
        stagingReachable: Boolean(data?.stagingReachable),
        peerAvailable: Boolean(data?.peerAvailable) || (Array.isArray(data?.peers) && data.peers.length > 0),
        peers: Array.isArray(data?.peers) ? data.peers : [],
        ready: Boolean(data?.ready),
        installCommand: typeof data?.installCommand === 'string' && data.installCommand
          ? data.installCommand
          : 'kompile install local-runtime',
        sourcesRoute: typeof data?.sourcesRoute === 'string' && data.sourcesRoute
          ? data.sourcesRoute
          : '/sources?tab=sources&kind=local-runtime',
        setupMessage: typeof data?.setupMessage === 'string' ? data.setupMessage : '',
        engines: Array.isArray(data?.engines) ? data.engines : ['kokoro', 'piper'],
        kokoroVoices: Array.isArray(data?.kokoroVoices) && data.kokoroVoices.length > 0
          ? data.kokoroVoices
          : [...DEFAULT_KOKORO_VOICES],
        models: Array.isArray(data?.models) && data.models.length > 0
          ? data.models
          : [...DEFAULT_VOICE_MODELS],
      };
      this.status$.next(parsed);
      return parsed;
    } catch {
      return this.status$.value;
    } finally {
      this.statusLoading$.next(false);
    }
  }

  /**
   * Toggle playback for `id`: stops if already speaking `id`, otherwise starts streaming `text`.
   */
  async toggleSpeak(id: string, text: string, options: RealTimeAudioStreamOptions = {}): Promise<void> {
    if (this.isSpeaking(id)) {
      this.stop();
      return;
    }
    await this.speak(id, text, options);
  }

  /**
   * Stream synthesized mono PCM16LE audio for `text` and play each chunk immediately.
   */
  async speak(id: string, text: string, options: RealTimeAudioStreamOptions = {}): Promise<void> {
    const trimmed = (text || '').trim();
    if (!trimmed) {
      return;
    }

    this.stop();
    this.error$.next(null);
    this.speakingId$.next(id);

    const controller = new AbortController();
    this.abortController = controller;

    const currentSettings = this.settings$.value;
    const effectiveMode = options.executionMode ?? currentSettings.executionMode ?? 'auto';
    const effectivePeer = (options.peer !== undefined ? options.peer : currentSettings.peer || '').trim();
    const effectiveModel = (options.model !== undefined ? options.model : currentSettings.model || '').trim();
    const effectiveVoice = (options.voice !== undefined ? options.voice : currentSettings.voice || '').trim();
    const effectiveSpeed = typeof options.speed === 'number' ? options.speed : currentSettings.speed;

    const endpoint = options.endpointPath || this.defaultEndpoint;
    const payload: Record<string, unknown> = {
      text: trimmed,
      format: 'pcm',
      executionMode: effectiveMode,
    };
    if (effectivePeer) payload['peer'] = effectivePeer;
    if (effectiveModel) payload['model'] = effectiveModel;
    if (effectiveVoice) payload['voice'] = effectiveVoice;
    if (options.language) payload['language'] = options.language;
    if (typeof effectiveSpeed === 'number' && Number.isFinite(effectiveSpeed)) {
      payload['speed'] = effectiveSpeed;
    }
    if (typeof options.sampleRate === 'number') payload['sampleRate'] = options.sampleRate;
    if (typeof options.isPhonemes === 'boolean') payload['isPhonemes'] = options.isPhonemes;
    if (options.stagingUrl) payload['stagingUrl'] = options.stagingUrl;

    try {
      const response = await fetch(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
        signal: controller.signal,
      });

      if (!response.ok) {
        let message = `Audio stream failed (HTTP ${response.status})`;
        try {
          const errJson = await response.json();
          if (errJson?.error?.message) {
            message = errJson.error.message;
          } else if (typeof errJson?.error === 'string') {
            message = errJson.error;
          } else if (typeof errJson?.message === 'string') {
            message = errJson.message;
          }
        } catch {
          // non-JSON error body
        }
        throw new Error(message);
      }

      const srHeader = response.headers.get('X-Audio-Sample-Rate');
      const parsedSr = srHeader ? parseInt(srHeader, 10) : 24000;
      const sampleRate = Number.isFinite(parsedSr) && parsedSr > 0 ? parsedSr : 24000;

      const ctx = this.ensureAudioContext(sampleRate);
      if (ctx.state === 'suspended') {
        await ctx.resume();
      }
      this.nextPlayTime = ctx.currentTime + 0.02;

      const reader = response.body?.getReader();
      if (!reader) {
        throw new Error('Browser response stream unavailable');
      }

      let carry: Uint8Array | null = null;
      while (!controller.signal.aborted) {
        const { done, value } = await reader.read();
        if (done) {
          break;
        }
        if (!value || value.byteLength === 0) {
          continue;
        }

        const combined: Uint8Array = carry ? this.concatBytes(carry, value) : value;
        const evenLength = combined.byteLength & ~1;
        carry = (combined.byteLength & 1) === 1 ? combined.slice(evenLength) : null;

        if (evenLength > 0) {
          this.schedulePcm16LeChunk(ctx, combined.subarray(0, evenLength), sampleRate);
        }
      }

      if (!controller.signal.aborted) {
        const remainingMs = Math.max(0, Math.round((this.nextPlayTime - ctx.currentTime) * 1000));
        await new Promise<void>((resolve) => {
          const timer = setTimeout(() => resolve(), remainingMs);
          controller.signal.addEventListener('abort', () => {
            clearTimeout(timer);
            resolve();
          }, { once: true });
        });
      }
    } catch (err: unknown) {
      if (controller.signal.aborted) {
        return;
      }
      const message = err instanceof Error ? err.message : String(err);
      this.error$.next(message);
    } finally {
      if (this.abortController === controller) {
        this.abortController = null;
        if (this.speakingId$.value === id) {
          this.speakingId$.next(null);
        }
      }
    }
  }

  /**
   * Immediately abort any active stream and stop all scheduled Web Audio nodes.
   */
  stop(): void {
    if (this.abortController) {
      this.abortController.abort();
      this.abortController = null;
    }
    for (const src of this.activeSources) {
      try {
        src.stop();
        src.disconnect();
      } catch {
        // node may already have finished
      }
    }
    this.activeSources = [];
    this.nextPlayTime = 0;
    if (this.speakingId$.value !== null) {
      this.speakingId$.next(null);
    }
  }

  private ensureAudioContext(sampleRate: number): AudioContext {
    if (this.audioCtx && this.audioCtx.state !== 'closed') {
      return this.audioCtx;
    }
    const AudioCtxCtor = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
    this.audioCtx = new AudioCtxCtor({ sampleRate });
    return this.audioCtx;
  }

  private schedulePcm16LeChunk(ctx: AudioContext, pcmBytes: Uint8Array, sampleRate: number): void {
    const sampleCount = pcmBytes.byteLength >> 1;
    if (sampleCount <= 0) {
      return;
    }
    const view = new DataView(pcmBytes.buffer, pcmBytes.byteOffset, pcmBytes.byteLength);
    const audioBuffer = ctx.createBuffer(1, sampleCount, sampleRate);
    const channel = audioBuffer.getChannelData(0);
    for (let i = 0; i < sampleCount; i++) {
      channel[i] = view.getInt16(i * 2, true) / 32768.0;
    }

    const source = ctx.createBufferSource();
    source.buffer = audioBuffer;
    source.connect(ctx.destination);

    const startAt = Math.max(ctx.currentTime + 0.005, this.nextPlayTime);
    source.start(startAt);
    this.nextPlayTime = startAt + audioBuffer.duration;
    this.activeSources.push(source);
    source.onended = () => {
      const idx = this.activeSources.indexOf(source);
      if (idx >= 0) {
        this.activeSources.splice(idx, 1);
      }
    };
  }

  private concatBytes(a: Uint8Array, b: Uint8Array): Uint8Array {
    const merged = new Uint8Array(a.byteLength + b.byteLength);
    merged.set(a, 0);
    merged.set(b, a.byteLength);
    return merged;
  }

  private loadPersistedSettings(): VoicePlaybackSettings {
    try {
      if (typeof localStorage === 'undefined') {
        return { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
      }
      const raw = localStorage.getItem(VOICE_PLAYBACK_STORAGE_KEY);
      if (!raw) {
        return { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
      }
      const parsed = JSON.parse(raw);
      const executionMode: VoiceExecutionMode =
        parsed?.executionMode === 'local'
        || parsed?.executionMode === 'peer'
        || parsed?.executionMode === 'staging'
        || parsed?.executionMode === 'auto'
          ? parsed.executionMode
          : DEFAULT_VOICE_PLAYBACK_SETTINGS.executionMode;
      const engine: VoicePlaybackEngine =
        parsed?.engine === 'piper' || parsed?.engine === 'kokoro' || parsed?.engine === 'custom'
          ? parsed.engine
          : DEFAULT_VOICE_PLAYBACK_SETTINGS.engine;
      const speed = typeof parsed?.speed === 'number' && Number.isFinite(parsed.speed)
        ? Math.min(2.0, Math.max(0.5, parsed.speed))
        : DEFAULT_VOICE_PLAYBACK_SETTINGS.speed;
      return {
        enabled: Boolean(parsed?.enabled),
        executionMode,
        peer: typeof parsed?.peer === 'string' ? parsed.peer.trim() : DEFAULT_VOICE_PLAYBACK_SETTINGS.peer,
        engine,
        model: typeof parsed?.model === 'string' && parsed.model.trim()
          ? parsed.model.trim()
          : DEFAULT_VOICE_PLAYBACK_SETTINGS.model,
        voice: typeof parsed?.voice === 'string' ? parsed.voice.trim() : DEFAULT_VOICE_PLAYBACK_SETTINGS.voice,
        speed,
        autoPlay: Boolean(parsed?.autoPlay),
      };
    } catch {
      return { ...DEFAULT_VOICE_PLAYBACK_SETTINGS };
    }
  }

  private persistSettings(settings: VoicePlaybackSettings): void {
    try {
      if (typeof localStorage !== 'undefined') {
        localStorage.setItem(VOICE_PLAYBACK_STORAGE_KEY, JSON.stringify(settings));
      }
    } catch {
      // ignore storage errors
    }
  }
}
