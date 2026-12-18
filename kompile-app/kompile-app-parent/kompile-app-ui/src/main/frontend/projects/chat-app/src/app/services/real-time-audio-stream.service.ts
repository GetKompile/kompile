import { Injectable } from '@angular/core';
import { BehaviorSubject } from 'rxjs';

export interface RealTimeAudioStreamOptions {
  voice?: string;
  language?: string;
  speed?: number;
  sampleRate?: number;
  isPhonemes?: boolean;
  stagingUrl?: string;
  endpointPath?: string;
}

/**
 * Browser real-time PCM16LE audio streaming client for the Kompile Web Chat Harness.
 *
 * Streams raw chunked `pcm_s16le` bytes from `POST /api/agents/chat/audio/stream`
 * (proxied to Model Staging `/v1/audio/speech`) via Fetch `ReadableStream` and schedules
 * gapless playback buffers on the Web Audio API `AudioContext` as each chunk arrives.
 */
@Injectable({ providedIn: 'root' })
export class RealTimeAudioStreamService {
  private readonly defaultEndpoint = '/api/agents/chat/audio/stream';

  private audioCtx: AudioContext | null = null;
  private abortController: AbortController | null = null;
  private activeSources: AudioBufferSourceNode[] = [];
  private nextPlayTime = 0;

  readonly speakingId$ = new BehaviorSubject<string | null>(null);
  readonly error$ = new BehaviorSubject<string | null>(null);

  get currentSpeakingId(): string | null {
    return this.speakingId$.value;
  }

  isSpeaking(id: string): boolean {
    return this.speakingId$.value === id;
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

    const endpoint = options.endpointPath || this.defaultEndpoint;
    const payload: Record<string, unknown> = {
      text: trimmed,
      format: 'pcm',
    };
    if (options.voice) payload['voice'] = options.voice;
    if (options.language) payload['language'] = options.language;
    if (typeof options.speed === 'number') payload['speed'] = options.speed;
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
}
