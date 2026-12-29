/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { BrowserWebGpuChatService, SdxWasmModule, SdxWasmRunnerHandle, SdxWasmTokenizerHandle } from './browser-webgpu-chat.service';

describe('BrowserWebGpuChatService', () => {
  it('loads a WebGPU .sdz model, streams decoded tokens from WASM, and stops on EOS', async () => {
    const svc = new BrowserWebGpuChatService();
    const writtenTokens: number[][] = [];
    const emittedSteps = [10, 11, 2]; // "Hello", " world", <eos>
    let stepCursor = 0;

    const fakeRunner: SdxWasmRunnerHandle = {
      plan_summary_json: () => JSON.stringify({
        version: 1,
        flags: 0,
        numBuffers: 2,
        numWeights: 1,
        numShaders: 2,
        numSteps: 2,
        inputs: [{ id: 0, name: 'input_ids', dtype: 'I64', byteSize: 8, shape: [1, 1] }],
        outputs: [{ id: 1, name: 'logits', dtype: 'F32', byteSize: 64, shape: [1, 1, 16] }]
      }),
      list_entries_json: () => JSON.stringify(['plan.bin', 'tokenizer.json']),
      read_entry_text: (name: string) => name === 'tokenizer.json' ? '{"model":{"type":"BPE"}}' : '',
      write_input_bytes: () => undefined,
      write_input_f32: () => undefined,
      write_input_i32: () => undefined,
      write_input_i64_from_i32: () => undefined,
      write_input_by_index_bytes: () => undefined,
      write_input_by_index_f32: () => undefined,
      write_input_by_index_i32: (_idx: number, data: Int32Array) => { writtenTokens.push(Array.from(data)); },
      write_input_by_index_i64_from_i32: (_idx: number, data: Int32Array) => { writtenTokens.push(Array.from(data)); },
      run: async () => JSON.stringify({ numGpuDispatches: 2, numComputePasses: 1, numBufferCopies: 0, totalWeightBytesStreamed: 128, numPhysicalBuffers: 2 }),
      read_output_bytes: async () => new Uint8Array(64),
      read_output_f32: async () => new Float32Array(16),
      read_output_by_index_bytes: async () => new Uint8Array(64),
      read_output_by_index_f32: async () => new Float32Array(16),
      sample_logits_by_index_f32: async () => emittedSteps[stepCursor++] ?? 2
    };

    class FakeTokenizer implements SdxWasmTokenizerHandle {
      vocab_size(): number { return 16; }
      eos_ids(): Int32Array { return new Int32Array([2]); }
      format_chat(messagesJson: string): string {
        const msgs = JSON.parse(messagesJson) as Array<{ content: string }>;
        return msgs.map(m => m.content).join('\n');
      }
      encode(): Int32Array { return new Int32Array([5, 6]); }
      decode(ids: Int32Array): string {
        return Array.from(ids).map(id => (id === 10 ? 'Hello' : id === 11 ? ' world' : '')).join('');
      }
    }

    const fakeMod: SdxWasmModule = {
      default: async () => undefined,
      SdxWebRunner: {
        from_sdz_bytes: async () => fakeRunner
      },
      SdxWebTokenizer: FakeTokenizer
    };

    svc.wasmModuleLoader = async () => fakeMod;
    svc.fetchImpl = (async () => new Response(new Uint8Array([0x50, 0x4b, 0x05, 0x06]), { status: 200 })) as typeof fetch;

    const deltas: string[] = [];
    const stats = await svc.generateStream(
      'web/demo-llm',
      [{ role: 'user', content: 'Hi' }],
      delta => deltas.push(delta),
      { maxTokens: 8, temperature: 0 }
    );

    expect(deltas.join('')).toBe('Hello world');
    expect(stats.stoppedReason).toBe('eos');
    expect(stats.promptTokens).toBe(2);
    expect(stats.completionTokens).toBe(2);
    expect(writtenTokens.length).toBeGreaterThanOrEqual(3);
    expect(svc.snapshot.status).toBe('ready');
    expect(svc.snapshot.hasTokenizer).toBeTrue();
  });

  it('auto-compiles a raw .sdz via /web-runner/prepare SSE stream and hands off to WebGPU load', async () => {
    const svc = new BrowserWebGpuChatService();
    const fetchedUrls: string[] = [];
    const seenStatuses: string[] = [];
    const seenDetails: string[] = [];
    const sub = svc.state$.subscribe(s => {
      seenStatuses.push(s.status);
      if (s.detail) seenDetails.push(s.detail);
    });

    const fakeRunner: SdxWasmRunnerHandle = {
      plan_summary_json: () => JSON.stringify({
        version: 1,
        flags: 0,
        numBuffers: 2,
        numWeights: 1,
        numShaders: 3,
        numSteps: 3,
        inputs: [{ id: 0, name: 'x', dtype: 'F32', byteSize: 32, shape: [8] }],
        outputs: [{ id: 1, name: 'y', dtype: 'F32', byteSize: 32, shape: [8] }]
      }),
      list_entries_json: () => JSON.stringify(['plan.bin']),
      read_entry_text: () => '',
      write_input_bytes: () => undefined,
      write_input_f32: () => undefined,
      write_input_i32: () => undefined,
      write_input_i64_from_i32: () => undefined,
      write_input_by_index_bytes: () => undefined,
      write_input_by_index_f32: () => undefined,
      write_input_by_index_i32: () => undefined,
      write_input_by_index_i64_from_i32: () => undefined,
      run: async () => '{}',
      read_output_bytes: async () => new Uint8Array(32),
      read_output_f32: async () => new Float32Array(8),
      read_output_by_index_bytes: async () => new Uint8Array(32),
      read_output_by_index_f32: async () => new Float32Array(8),
      sample_logits_by_index_f32: async () => 0
    };

    svc.wasmModuleLoader = async () => ({
      default: async () => undefined,
      SdxWebRunner: { from_sdz_bytes: async () => fakeRunner }
    });

    svc.fetchImpl = (async (input: RequestInfo | URL) => {
      const url = String(input);
      fetchedUrls.push(url);
      if (url.endsWith('/web-runner/prepare')) {
        return new Response(JSON.stringify({
          ok: true,
          status: 'compiling',
          jobId: 'webprep-42',
          modelId: 'chat/raw-qwen',
          readyModelId: 'web/chat-raw-qwen/model',
          stage: 'queued',
          progress: 5,
          message: 'Queued WebGPU/WASM compilation'
        }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      return new Response(new Uint8Array([0x50, 0x4b, 0x05, 0x06]), { status: 200 });
    }) as typeof fetch;

    const listeners: Record<string, Array<(ev: Event) => void>> = {};
    let closed = false;
    let openedStreamUrl = '';
    svc.eventSourceFactory = (url: string) => {
      openedStreamUrl = url;
      const es = {
        addEventListener: (type: string, fn: (ev: Event) => void) => {
          listeners[type] = listeners[type] || [];
          listeners[type].push(fn);
        },
        close: () => { closed = true; }
      } as unknown as EventSource;
      setTimeout(() => {
        (listeners['progress'] || []).forEach(fn => fn(new MessageEvent('progress', {
          data: JSON.stringify({
            status: 'compiling',
            stage: 'lowering_spirv',
            progress: 70,
            message: 'Lowering MLIR KernelSpec to SPIR-V'
          })
        })));
        (listeners['done'] || []).forEach(fn => fn(new MessageEvent('done', {
          data: JSON.stringify({
            status: 'ready',
            stage: 'ready',
            progress: 100,
            readyModelId: 'web/chat-raw-qwen/model',
            message: 'Compiled 3 SPIR-V shaders'
          })
        })));
      }, 0);
      return es;
    };

    const summary = await svc.loadModel('chat/raw-qwen');
    sub.unsubscribe();

    expect(openedStreamUrl).toContain('/web-runner/prepare/webprep-42/stream');
    expect(closed).toBeTrue();
    expect(seenStatuses).toContain('compiling');
    expect(seenDetails.some(d => d.includes('Lowering MLIR KernelSpec to SPIR-V'))).toBeTrue();
    expect(fetchedUrls.some(u => u.includes('/web-runner/model?modelId=web%2Fchat-raw-qwen%2Fmodel'))).toBeTrue();
    expect(summary.numShaders).toBe(3);
    expect(svc.snapshot.status).toBe('ready');
    expect(svc.snapshot.resolvedModelId).toBe('web/chat-raw-qwen/model');
  });

  it('paces long prefill with sync_gpu, reuses exact multi-turn prefix, and recovers after device loss', async () => {
    const svc = new BrowserWebGpuChatService();
    let syncCalls = 0;
    let stateResetCount = 0;
    let runnerLoads = 0;
    let failNextSample = false;
    const executedPositions: number[] = [];

    const makeRunner = (): SdxWasmRunnerHandle => ({
      plan_summary_json: () => JSON.stringify({
        version: 1,
        flags: 0,
        numBuffers: 5,
        numWeights: 1,
        numShaders: 2,
        numSteps: 2,
        inputs: [
          { id: 0, name: 'input_ids', dtype: 'I64', byteSize: 8, shape: [1, 1] },
          { id: 1, name: 'cache_position', dtype: 'I64', byteSize: 8, shape: [] },
          { id: 2, name: 'past_conv_state.0', dtype: 'F16', byteSize: 16, shape: [1, 4, 2] },
          { id: 3, name: '_causal_mask', dtype: 'F32', byteSize: 256, shape: [1, 1, 1, 64] }
        ],
        outputs: [
          { id: 4, name: 'conv_state_out_0', dtype: 'F16', byteSize: 16, shape: [1, 4, 2] },
          { id: 5, name: 'lm_logits_last', dtype: 'F32', byteSize: 64, shape: [1, 1, 16] }
        ]
      }),
      list_entries_json: () => JSON.stringify(['plan.bin', 'tokenizer.json']),
      read_entry_text: (name: string) => name === 'tokenizer.json' ? '{"model":{"type":"BPE"}}' : '',
      write_input_bytes: () => undefined,
      write_input_f32: () => undefined,
      write_input_i32: () => undefined,
      write_input_i64_from_i32: () => undefined,
      write_input_by_index_bytes: (idx: number) => {
        if (idx === 2) stateResetCount++;
      },
      write_input_by_index_f32: () => undefined,
      write_input_by_index_i32: (idx: number, data: Int32Array) => {
        if (idx === 1) executedPositions.push(data[0]);
      },
      write_input_by_index_i64_from_i32: (idx: number, data: Int32Array) => {
        if (idx === 1) executedPositions.push(data[0]);
      },
      set_state_loopbacks: () => undefined,
      run: async () => '{}',
      sync_gpu: async () => { syncCalls++; },
      read_output_bytes: async () => new Uint8Array(64),
      read_output_f32: async () => new Float32Array(16),
      read_output_by_index_bytes: async () => new Uint8Array(64),
      read_output_by_index_f32: async () => new Float32Array(16),
      sample_logits_by_index_f32: async () => {
        if (failNextSample) {
          failNextSample = false;
          throw new Error('execution error: buffer map_async failed (BufferAsyncError) for lm_logits_last');
        }
        return 2; // EOS immediately
      }
    });

    let encodedPrompt: number[] = [];
    class SeqTokenizer implements SdxWasmTokenizerHandle {
      vocab_size(): number { return 16; }
      eos_ids(): Int32Array { return new Int32Array([2]); }
      format_chat(messagesJson: string): string { return messagesJson; }
      encode(): Int32Array { return new Int32Array(encodedPrompt); }
      decode(): string { return ''; }
    }

    svc.wasmModuleLoader = async () => ({
      default: async () => undefined,
      SdxWebRunner: {
        from_sdz_bytes: async () => {
          runnerLoads++;
          return makeRunner();
        }
      },
      SdxWebTokenizer: SeqTokenizer
    });
    svc.fetchImpl = (async () => new Response(new Uint8Array([0x50, 0x4b, 0x05, 0x06]), { status: 200 })) as typeof fetch;

    // Turn 1: 20-token prompt -> must call sync_gpu periodically during prefill (not queue unboundedly).
    encodedPrompt = Array.from({ length: 20 }, (_, i) => 10 + i);
    await svc.generateStream('web/demo-llm', [{ role: 'user', content: 'turn1' }], () => undefined, { maxTokens: 4 });
    expect(syncCalls).toBeGreaterThanOrEqual(2);
    expect(stateResetCount).toBe(1);
    expect(executedPositions[0]).toBe(0);
    expect(executedPositions[executedPositions.length - 1]).toBe(19);

    // Turn 2: strict extension of Turn 1 tokens -> reuses resident KV/conv state without reset, starting at pos 20.
    executedPositions.length = 0;
    encodedPrompt = Array.from({ length: 24 }, (_, i) => 10 + i);
    await svc.generateStream('web/demo-llm', [{ role: 'user', content: 'turn2' }], () => undefined, { maxTokens: 4 });
    expect(stateResetCount).toBe(1);
    expect(executedPositions).toEqual([20, 21, 22, 23]);

    // Turn 3: device loss (BufferAsyncError) invalidates the dead runner; Turn 4 automatically reloads cleanly.
    failNextSample = true;
    encodedPrompt = Array.from({ length: 26 }, (_, i) => 10 + i);
    let caught = false;
    try {
      await svc.generateStream('web/demo-llm', [{ role: 'user', content: 'turn3' }], () => undefined, { maxTokens: 4 });
    } catch {
      caught = true;
    }
    expect(caught).toBeTrue();
    expect(svc.snapshot.status).toBe('error');

    encodedPrompt = [10, 11, 12];
    await svc.generateStream('web/demo-llm', [{ role: 'user', content: 'turn4' }], () => undefined, { maxTokens: 4 });
    expect(runnerLoads).toBe(2);
    expect(svc.snapshot.status).toBe('ready');
  });
});
