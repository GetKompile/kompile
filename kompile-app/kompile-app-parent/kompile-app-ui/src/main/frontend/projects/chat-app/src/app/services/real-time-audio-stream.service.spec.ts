import { TestBed } from '@angular/core/testing';
import {
  RealTimeAudioStreamService,
  VOICE_PLAYBACK_STORAGE_KEY,
} from './real-time-audio-stream.service';

describe('RealTimeAudioStreamService', () => {
  let service: RealTimeAudioStreamService;
  let originalFetch: typeof window.fetch;

  beforeEach(() => {
    localStorage.removeItem(VOICE_PLAYBACK_STORAGE_KEY);
    originalFetch = window.fetch;
    TestBed.configureTestingModule({});
    service = TestBed.inject(RealTimeAudioStreamService);
    service.resetSettings();
  });

  afterEach(() => {
    service.resetSettings();
    window.fetch = originalFetch;
    localStorage.removeItem(VOICE_PLAYBACK_STORAGE_KEY);
  });

  it('defaults to disabled (strictly opt-in) with Kokoro preset', () => {
    expect(service.enabled).toBeFalse();
    expect(service.settings.engine).toBe('kokoro');
    expect(service.settings.model).toBe('kokoro-82m-v1.0-int8');
    expect(service.settings.voice).toBe('af_heart');
    expect(service.settings.autoPlay).toBeFalse();
  });

  it('switches cleanly between Kokoro, Piper, and custom model IDs and persists settings', () => {
    service.setEngine('piper');
    expect(service.settings.engine).toBe('piper');
    expect(service.settings.model).toBe('piper-en-us-lessac-medium');
    expect(service.settings.voice).toBe('');

    service.setEngine('custom');
    service.updateSettings({ model: 'my-custom-piper-fr-v2', voice: 'speaker_3', speed: 1.25 });
    expect(service.settings.model).toBe('my-custom-piper-fr-v2');
    expect(service.settings.voice).toBe('speaker_3');
    expect(service.settings.speed).toBe(1.25);

    const stored = JSON.parse(localStorage.getItem(VOICE_PLAYBACK_STORAGE_KEY) || '{}');
    expect(stored.model).toBe('my-custom-piper-fr-v2');
    expect(stored.engine).toBe('custom');
  });

  it('loads local-runtime and Piper/Kokoro status from /api/agents/chat/audio/status', async () => {
    const fetchSpy = jasmine.createSpy('fetch').and.resolveTo(
      new Response(
        JSON.stringify({
          configured: true,
          stagingUrl: 'http://localhost:8090',
          streamPath: '/api/agents/chat/audio/stream',
          formats: ['pcm', 'sse'],
          requiresLocalRuntime: true,
          localRuntimeInstalled: false,
          stagingReachable: false,
          ready: false,
          installCommand: 'kompile install local-runtime',
          sourcesRoute: '/sources?tab=sources&kind=local-runtime',
          setupMessage: 'Voice playback requires downloading and using local-runtime.',
          engines: ['kokoro', 'piper'],
          kokoroVoices: ['af_heart', 'bf_emma'],
          models: [
            {
              id: 'piper-en-us-lessac-medium',
              label: 'Piper en-US Lessac (Medium)',
              engine: 'piper',
              defaultVoice: '',
              sampleRateHz: 22050,
              installed: true,
              preset: true,
            },
          ],
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    window.fetch = fetchSpy as unknown as typeof window.fetch;

    const status = await service.refreshStatus();
    expect(fetchSpy).toHaveBeenCalledWith('/api/agents/chat/audio/status', jasmine.any(Object));
    expect(status?.requiresLocalRuntime).toBeTrue();
    expect(status?.localRuntimeInstalled).toBeFalse();
    expect(status?.installCommand).toBe('kompile install local-runtime');
    expect(service.getModelsForEngine('piper')[0].id).toBe('piper-en-us-lessac-medium');
    expect(service.getModelsForEngine('piper')[0].installed).toBeTrue();
  });

  it('sends the specified Piper/Kokoro model, executionMode, and peer in POST /api/agents/chat/audio/stream', async () => {
    service.updateSettings({
      enabled: true,
      executionMode: 'peer',
      peer: 'gpu-box',
      engine: 'piper',
      model: 'piper-en-us-amy-low',
      voice: '',
      speed: 1.1,
    });

    let capturedBody: Record<string, unknown> | null = null;
    const fetchSpy = jasmine.createSpy('fetch').and.callFake(async (_url: string, init?: RequestInit) => {
      capturedBody = JSON.parse(String(init?.body || '{}'));
      return new Response(
        JSON.stringify({ error: 'local-runtime required' }),
        { status: 503, headers: { 'Content-Type': 'application/json' } }
      );
    });
    window.fetch = fetchSpy as unknown as typeof window.fetch;

    await service.speak('msg-0', 'Hello Piper');
    expect(capturedBody).toEqual(jasmine.objectContaining({
      text: 'Hello Piper',
      format: 'pcm',
      executionMode: 'peer',
      peer: 'gpu-box',
      model: 'piper-en-us-amy-low',
      speed: 1.1,
    }));
    expect(service.error$.value).toContain('local-runtime');
  });
});
