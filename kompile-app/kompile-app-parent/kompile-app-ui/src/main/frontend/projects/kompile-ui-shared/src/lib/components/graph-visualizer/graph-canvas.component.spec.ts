/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { ElementRef, SimpleChange, SimpleChanges } from '@angular/core';
import { fakeAsync, flushMicrotasks } from '@angular/core/testing';
import Graph from 'graphology';
import Sigma from 'sigma';
import { BehaviorSubject } from 'rxjs';

import { GraphCanvasComponent } from './graph-canvas.component';
import { D3Link, D3Node, D3VisualizationData } from '../../models/graph-models';

// How the canvas redraws as its data changes, and how it centres a requested node. Sigma draws
// with WebGL, so these run over the canvas's real graphology graph with a renderer that records.

/** Stands in for Sigma: it records refreshes, settings, events, and camera moves over the graph. */
class RecordingRenderer {
  readonly camera = {
    ratio: 1,
    animate: jasmine.createSpy('animate'),
    enable: () => undefined,
    disable: () => undefined,
    animatedReset: () => undefined,
  };
  readonly settings: Record<string, any> = {};
  readonly listeners = new Map<string, Array<(payload: any) => void>>();
  readonly refreshSpy = jasmine.createSpy('refresh');

  constructor(readonly graph: Graph) {}

  on(event: string, handler: (payload: any) => void): void {
    const list = this.listeners.get(event) || [];
    list.push(handler);
    this.listeners.set(event, list);
  }
  emit(event: string, payload: any): void {
    for (const handler of this.listeners.get(event) || []) {
      handler(payload);
    }
  }
  getMouseCaptor() { return { on: () => undefined }; }
  getCamera() { return this.camera; }
  setSetting(key: string, value: any): void { this.settings[key] = value; }
  refresh(opts?: any): void { this.refreshSpy(opts); }
  kill(): void {}

  /** Sigma reports positions in its own normalized frame; this one halves the graph coordinates. */
  getNodeDisplayData(key: string): { x: number; y: number } | undefined {
    if (!this.graph.hasNode(key)) return undefined;
    return { x: this.graph.getNodeAttribute(key, 'x') / 2, y: this.graph.getNodeAttribute(key, 'y') / 2 };
  }
}

class TestCanvas extends GraphCanvasComponent {
  recorder!: RecordingRenderer;
  readonly themeSubject = new BehaviorSubject<'light' | 'dark' | null>(null);
  readonly runOutsideAngularSpy = jasmine.createSpy('runOutsideAngular').and.callFake((fn: () => unknown) => fn());

  constructor() {
    const themeSubject = new BehaviorSubject<'light' | 'dark' | null>(null);
    const runOutsideSpy = jasmine.createSpy('runOutsideAngular').and.callFake((fn: () => unknown) => fn());
    super(
      { markForCheck: () => undefined } as any,
      { run: (fn: () => unknown) => fn(), runOutsideAngular: runOutsideSpy } as any,
      { theme$: themeSubject.asObservable(), get isDark() { return themeSubject.value === 'dark'; } } as any
    );
    this.themeSubject = themeSubject;
    this.runOutsideAngularSpy = runOutsideSpy;
    this.sigmaContainerRef = new ElementRef(document.createElement('div'));
  }

  protected override createRenderer(graph: Graph): Sigma {
    this.recorder = new RecordingRenderer(graph);
    return this.recorder as unknown as Sigma;
  }
}

function node(id: string): D3Node {
  return { id, type: 'ENTITY', label: id };
}

function link(source: string, target: string): D3Link {
  return { id: `${source}::${target}::SHARED_ENTITY`, source, target, type: 'SHARED_ENTITY', weight: 1 };
}

function data(ids: string[], links: D3Link[] = []): D3VisualizationData {
  return { nodes: ids.map(node), links };
}

function at(graph: Graph, id: string): { x: number; y: number } {
  return { x: graph.getNodeAttribute(id, 'x'), y: graph.getNodeAttribute(id, 'y') };
}

/** Sets inputs the way a template binding does: the fields first, then one ngOnChanges. */
function bind(
  canvas: GraphCanvasComponent,
  inputs: { data?: D3VisualizationData; focusNodeId?: string | null },
  firstChange = false
): void {
  const changes: SimpleChanges = {};
  if (inputs.data !== undefined) {
    changes['data'] = new SimpleChange(canvas.data, inputs.data, firstChange);
    canvas.data = inputs.data;
  }
  if (inputs.focusNodeId !== undefined) {
    changes['focusNodeId'] = new SimpleChange(canvas.focusNodeId, inputs.focusNodeId, firstChange);
    canvas.focusNodeId = inputs.focusNodeId;
  }
  canvas.ngOnChanges(changes);
}

describe('GraphCanvasComponent', () => {
  let focused: jasmine.Spy;
  let selected: jasmine.Spy;

  /** Creates the canvas as Angular does: the first bindings, then init. */
  function start(inputs: { data: D3VisualizationData; focusNodeId?: string | null }): TestCanvas {
    const canvas = new TestCanvas();
    focused = jasmine.createSpy('focused');
    selected = jasmine.createSpy('nodeSelected');
    canvas.focused.subscribe(focused);
    canvas.nodeSelected.subscribe(selected);
    bind(canvas, inputs, true);
    canvas.ngOnInit();
    return canvas;
  }

  describe('a focus request', () => {
    it('selects and centres a node drawn at start-up, then reports it', fakeAsync(() => {
      const canvas = start({ data: data(['a', 'b']), focusNodeId: 'b' });
      const position = canvas.recorder.getNodeDisplayData('b')!;

      expect(canvas.recorder.camera.animate)
        .toHaveBeenCalledOnceWith({ x: position.x, y: position.y, ratio: 0.5 }, { duration: 400 });
      expect(canvas.recorder.graph.getNodeAttribute('b', 'highlighted')).toBeTrue();
      expect(canvas.recorder.graph.getNodeAttribute('a', 'highlighted')).toBeFalse();
      // Reported after the change detection pass that applied it, not inside it.
      expect(focused).not.toHaveBeenCalled();

      flushMicrotasks();
      expect(focused).toHaveBeenCalledOnceWith(node('b'));
      expect(selected).not.toHaveBeenCalled();
    }));

    it('waits for a data change that draws the node', fakeAsync(() => {
      const canvas = start({ data: data(['a']), focusNodeId: 'b' });
      flushMicrotasks();
      expect(canvas.recorder.camera.animate).not.toHaveBeenCalled();
      expect(focused).not.toHaveBeenCalled();

      bind(canvas, { data: data(['a', 'b'], [link('a', 'b')]) });
      flushMicrotasks();

      const position = canvas.recorder.getNodeDisplayData('b')!;
      expect(canvas.recorder.camera.animate)
        .toHaveBeenCalledOnceWith({ x: position.x, y: position.y, ratio: 0.5 }, { duration: 400 });
      expect(focused).toHaveBeenCalledOnceWith(node('b'));
    }));

    it('waits for an expansion that draws the node', fakeAsync(() => {
      const canvas = start({ data: data(['a']), focusNodeId: 'b' });

      canvas.addNodesToGraph(data(['a', 'b'], [link('a', 'b')]));
      flushMicrotasks();

      const position = canvas.recorder.getNodeDisplayData('b')!;
      expect(canvas.recorder.camera.animate)
        .toHaveBeenCalledOnceWith({ x: position.x, y: position.y, ratio: 0.5 }, { duration: 400 });
      expect(canvas.recorder.graph.getNodeAttribute('b', 'highlighted')).toBeTrue();
      expect(focused).toHaveBeenCalledOnceWith(node('b'));
    }));

    it('is dropped when cleared before its node is drawn', fakeAsync(() => {
      const canvas = start({ data: data(['a']), focusNodeId: 'b' });

      bind(canvas, { focusNodeId: null });
      bind(canvas, { data: data(['a', 'b']) });
      flushMicrotasks();

      expect(canvas.recorder.camera.animate).not.toHaveBeenCalled();
      expect(canvas.recorder.graph.getNodeAttribute('b', 'highlighted')).not.toBeTrue();
      expect(focused).not.toHaveBeenCalled();
    }));

    it('gives way to a newer request', fakeAsync(() => {
      const canvas = start({ data: data(['a', 'c']), focusNodeId: 'b' });

      bind(canvas, { focusNodeId: 'c' });
      flushMicrotasks();
      expect(focused).toHaveBeenCalledOnceWith(node('c'));

      bind(canvas, { data: data(['a', 'b', 'c']) });
      flushMicrotasks();
      expect(canvas.recorder.camera.animate).toHaveBeenCalledTimes(1);
      expect(focused).toHaveBeenCalledTimes(1);
    }));

    it('is applied once', fakeAsync(() => {
      const canvas = start({ data: data(['a', 'b']), focusNodeId: 'b' });

      bind(canvas, { data: data(['a', 'b']) });
      canvas.addNodesToGraph(data(['b', 'c'], [link('b', 'c')]));
      flushMicrotasks();

      expect(canvas.recorder.camera.animate).toHaveBeenCalledTimes(1);
      expect(focused).toHaveBeenCalledTimes(1);
    }));

    it('keeps a closer zoom', fakeAsync(() => {
      const canvas = start({ data: data(['a']), focusNodeId: 'b' });
      canvas.recorder.camera.ratio = 0.2;

      bind(canvas, { data: data(['a', 'b']) });

      const position = canvas.recorder.getNodeDisplayData('b')!;
      expect(canvas.recorder.camera.animate)
        .toHaveBeenCalledOnceWith({ x: position.x, y: position.y, ratio: 0.2 }, { duration: 400 });
    }));
  });

  describe('a redraw', () => {
    it('leaves the graph alone when the same data arrives again', () => {
      const canvas = start({ data: data(['a', 'b'], [link('a', 'b')]) });
      const graph = canvas.recorder.graph;
      graph.setNodeAttribute('a', 'x', 999);  // where a drag left it
      graph.setNodeAttribute('a', 'y', -999);
      const clear = spyOn(graph, 'clear').and.callThrough();
      const addNode = spyOn(graph, 'addNode').and.callThrough();

      bind(canvas, { data: data(['a', 'b'], [link('a', 'b')]) });

      expect(clear).not.toHaveBeenCalled();
      expect(addNode).not.toHaveBeenCalled();
      expect(at(graph, 'a')).toEqual({ x: 999, y: -999 });
      expect(graph.edges()).toEqual(['a::b::SHARED_ENTITY']);
    });

    it('adds a new node without moving the others', () => {
      const canvas = start({ data: data(['a', 'b'], [link('a', 'b')]) });
      const graph = canvas.recorder.graph;
      const a = at(graph, 'a');
      const b = at(graph, 'b');
      const addNode = spyOn(graph, 'addNode').and.callThrough();

      bind(canvas, { data: data(['a', 'b', 'c'], [link('a', 'b'), link('b', 'c')]) });

      expect(addNode).toHaveBeenCalledOnceWith('c', jasmine.anything());
      expect(at(graph, 'a')).toEqual(a);
      expect(at(graph, 'b')).toEqual(b);
      expect(graph.edges().sort()).toEqual(['a::b::SHARED_ENTITY', 'b::c::SHARED_ENTITY']);
    });

    it('drops a node the data no longer has, with its edges', () => {
      const canvas = start({ data: data(['a', 'b', 'c'], [link('a', 'b'), link('b', 'c')]) });
      const graph = canvas.recorder.graph;

      bind(canvas, { data: data(['a', 'b'], [link('a', 'b')]) });

      expect(graph.nodes().sort()).toEqual(['a', 'b']);
      expect(graph.edges()).toEqual(['a::b::SHARED_ENTITY']);
    });

    it('drops an edge the data no longer has', () => {
      const canvas = start({ data: data(['a', 'b', 'c'], [link('a', 'b'), link('b', 'c')]) });
      const graph = canvas.recorder.graph;

      bind(canvas, { data: data(['a', 'b', 'c'], [link('a', 'b')]) });

      expect(graph.nodes().sort()).toEqual(['a', 'b', 'c']);
      expect(graph.edges()).toEqual(['a::b::SHARED_ENTITY']);
    });

    it('skips graphology mutations and sigma.refresh() when identical data arrives again', () => {
      const canvas = start({ data: data(['a', 'b'], [link('a', 'b')]) });
      const graph = canvas.recorder.graph;
      const mergeNode = spyOn(graph, 'mergeNodeAttributes').and.callThrough();
      const mergeEdge = spyOn(graph, 'mergeEdgeAttributes').and.callThrough();
      canvas.recorder.refreshSpy.calls.reset();

      bind(canvas, { data: data(['a', 'b'], [link('a', 'b')]) });

      expect(mergeNode).not.toHaveBeenCalled();
      expect(mergeEdge).not.toHaveBeenCalled();
      expect(canvas.recorder.refreshSpy).not.toHaveBeenCalled();
    });

    it('coalesces simultaneous data and overlay changes into a single sigma.refresh()', () => {
      const canvas = start({ data: data(['a', 'b'], [link('a', 'b')]) });
      canvas.recorder.refreshSpy.calls.reset();

      const nextData = data(['a', 'b', 'c'], [link('a', 'b'), link('b', 'c')]);
      const changes: SimpleChanges = {
        data: new SimpleChange(canvas.data, nextData, false),
        communityOverlayEnabled: new SimpleChange(false, true, false),
        communityMap: new SimpleChange(new Map(), new Map([['a', 1], ['b', 2]]), false),
      };
      canvas.data = nextData;
      canvas.communityOverlayEnabled = true;
      canvas.communityMap = new Map([['a', 1], ['b', 2]]);
      canvas.ngOnChanges(changes);

      expect(canvas.recorder.refreshSpy).toHaveBeenCalledTimes(1);
      expect(canvas.visibleCommunityIds).toEqual([1, 2]);
    });
  });

  describe('property visualization and interaction', () => {
    it('renders directed edges as arrows, bidirectional edges as lines, and populates semantic edge labels', () => {
      const directed: D3Link = {
        id: 'e-dir', source: 'a', target: 'b', type: 'CONTAINS',
        relationType: 'HAS_PART', weight: 1, bidirectional: false
      };
      const bidir: D3Link = {
        id: 'e-bi', source: 'a', target: 'c', type: 'SHARED_ENTITY',
        weight: 0.8, bidirectional: true
      };
      const ambiguous: D3Link = {
        id: 'e-amb', source: 'b', target: 'c', type: 'USER_DEFINED',
        weight: 0.6, provenanceType: 'AMBIGUOUS'
      };
      const canvas = start({ data: data(['a', 'b', 'c'], [directed, bidir, ambiguous]) });
      const graph = canvas.recorder.graph;

      expect(graph.getEdgeAttribute('e-dir', 'type')).toBe('arrow');
      expect(graph.getEdgeAttribute('e-dir', 'label')).toBe('has part');
      expect(graph.getEdgeAttribute('e-dir', 'color')).toBe('#3F51B5');
      expect(graph.getEdgeAttribute('e-bi', 'type')).toBe('line');
      expect(graph.getEdgeAttribute('e-amb', 'color')).toBe('#FFB300');
      expect(canvas.hasDirectedEdges).toBeTrue();
      expect(canvas.hasAmbiguousEdges).toBeTrue();
      expect(canvas.visibleEdgeTypes).toContain('CONTAINS');
    });

    it('visually distinguishes stale nodes, hub degree size, and IDENTIFIER/ALIAS legend entries', () => {
      const hub: D3Node = { id: 'hub', type: 'ALIAS', label: 'Alias Hub', edgeCount: 16 };
      const leaf: D3Node = { id: 'leaf', type: 'ALIAS', label: 'Alias Leaf', edgeCount: 0 };
      const stale: D3Node = { id: 'stale', type: 'IDENTIFIER', label: 'GTIN', stale: true };
      const fresh: D3Node = { id: 'fresh', type: 'IDENTIFIER', label: 'GTIN2', stale: false };
      const canvas = start({ data: { nodes: [hub, leaf, stale, fresh], links: [] } });
      const graph = canvas.recorder.graph;

      expect(graph.getNodeAttribute('hub', 'size')).toBeGreaterThan(graph.getNodeAttribute('leaf', 'size'));
      expect(graph.getNodeAttribute('stale', 'color')).not.toBe(graph.getNodeAttribute('fresh', 'color'));
      expect(canvas.hasStaleNodes).toBeTrue();
      expect(canvas.visibleNodeTypes).toContain('ALIAS');
      expect(canvas.visibleNodeTypes).toContain('IDENTIFIER');
    });

    it('updates Sigma labelColor and edgeLabelColor on dark theme toggle without mutating graph nodes', () => {
      const canvas = start({ data: data(['a', 'b'], [link('a', 'b')]) });
      const mergeNode = spyOn(canvas.recorder.graph, 'mergeNodeAttributes').and.callThrough();

      canvas.themeSubject.next('dark');

      expect(canvas.recorder.settings['labelColor']).toEqual({ color: '#e2e8f0' });
      expect(canvas.recorder.settings['edgeLabelColor']).toEqual({ color: '#cbd5e1' });
      expect(mergeNode).not.toHaveBeenCalled();

      canvas.themeSubject.next('light');
      expect(canvas.recorder.settings['labelColor']).toEqual({ color: '#1a1f36' });
    });

    it('initializes Sigma outside NgZone and updates selection highlights in O(1)', () => {
      const canvas = start({ data: data(['a', 'b', 'c', 'd'], [link('a', 'b'), link('b', 'c')]) });
      expect(canvas.runOutsideAngularSpy).toHaveBeenCalled();

      const mergeNode = spyOn(canvas.recorder.graph, 'mergeNodeAttributes').and.callThrough();
      const mergeEdge = spyOn(canvas.recorder.graph, 'mergeEdgeAttributes').and.callThrough();

      canvas.recorder.emit('clickNode', { node: 'a' });

      // Only the clicked node 'a' is mutated (O(1), not all 4 nodes + 2 edges)
      expect(mergeNode).toHaveBeenCalledTimes(1);
      expect(mergeEdge).not.toHaveBeenCalled();
      expect(selected).toHaveBeenCalledOnceWith(node('a'));
    });

    it('emits edgeSelected on clickEdge and clears node selection', () => {
      const edgeLink = link('a', 'b');
      const canvas = start({ data: data(['a', 'b'], [edgeLink]) });
      const edgeSelected = jasmine.createSpy('edgeSelected');
      canvas.edgeSelected.subscribe(edgeSelected);

      canvas.recorder.emit('clickNode', { node: 'a' });
      canvas.recorder.emit('clickEdge', { edge: edgeLink.id });

      expect(edgeSelected).toHaveBeenCalledOnceWith(edgeLink);
      expect(selected).toHaveBeenCalledWith(null);
    });
  });
});
