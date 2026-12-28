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
});
