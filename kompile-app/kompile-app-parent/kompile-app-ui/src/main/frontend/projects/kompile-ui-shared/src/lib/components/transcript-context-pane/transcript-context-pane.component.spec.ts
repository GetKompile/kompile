/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { SimpleChange } from '@angular/core';
import { of } from 'rxjs';
import { TranscriptContextPaneComponent } from './transcript-context-pane.component';
import {
  DiffIndexService,
  TranscriptContextResponse,
  TranscriptContextTurn
} from '../../services/diff-index.service';

describe('TranscriptContextPaneComponent', () => {
  let component: TranscriptContextPaneComponent;
  let diffIndex: jasmine.SpyObj<DiffIndexService>;

  const makeTurn = (index: number, role: string, content: string, anchor = false, precedingPrompt = false): TranscriptContextTurn => ({
    index,
    role,
    content,
    timestamp: `2026-12-08T10:00:${String(index).padStart(2, '0')}Z`,
    anchor,
    precedingPrompt,
    truncated: false,
    relatedEntryIds: anchor ? ['entry-1'] : [],
    touchedFiles: anchor ? ['/repo/Foo.java'] : []
  });

  const centeredResponse: TranscriptContextResponse = {
    available: true,
    unavailableReason: null,
    sessionId: 'sess-12345678',
    transcriptId: 'sess-12345678',
    conversationTitle: 'Fix Foo Service',
    source: 'kompile',
    anchorEntryId: 'entry-1',
    anchorFilePath: '/repo/Foo.java',
    anchorTimestamp: '2026-12-08T10:00:10Z',
    totalTurns: 30,
    windowStart: 8,
    windowEnd: 12,
    anchorTurnIndex: 10,
    precedingPromptIndex: 9,
    anchorReason: 'timestamp_file',
    hasEarlier: true,
    hasLater: true,
    turns: [
      makeTurn(8, 'assistant', 'Turn 8'),
      makeTurn(9, 'user', 'Fix Foo.java please', false, true),
      makeTurn(10, 'assistant', 'Updated Foo.java', true, false),
      makeTurn(11, 'user', 'Looks good'),
      makeTurn(12, 'assistant', 'Running tests')
    ]
  };

  beforeEach(() => {
    diffIndex = jasmine.createSpyObj<DiffIndexService>('DiffIndexService', [
      'getEntryTranscriptContext',
      'getSessionTranscriptContext'
    ]);
    diffIndex.getEntryTranscriptContext.and.returnValue(of(centeredResponse));
    diffIndex.getSessionTranscriptContext.and.returnValue(of(centeredResponse));

    component = new TranscriptContextPaneComponent(diffIndex);
  });

  it('loads anchored window when entryId changes and browses earlier and later turns', () => {
    component.entryId = 'entry-1';
    component.ngOnChanges({ entryId: new SimpleChange(undefined, 'entry-1', true) });

    expect(diffIndex.getEntryTranscriptContext).toHaveBeenCalledWith('entry-1', { before: 4, after: 4 });
    expect(component.turns.length).toBe(5);
    expect(component.windowStart).toBe(8);
    expect(component.windowEnd).toBe(12);
    expect(component.hasEarlier).toBeTrue();
    expect(component.hasLater).toBeTrue();

    // Load earlier turns (0..7)
    diffIndex.getEntryTranscriptContext.and.returnValue(of({
      ...centeredResponse,
      windowStart: 0,
      windowEnd: 7,
      hasEarlier: false,
      turns: [makeTurn(0, 'user', 'Initial prompt'), makeTurn(7, 'user', 'Turn 7')]
    }));
    component.loadEarlier();
    expect(component.windowStart).toBe(0);
    expect(component.hasEarlier).toBeFalse();
    expect(component.turns[0].index).toBe(0);

    // Load later turns (13..20)
    diffIndex.getEntryTranscriptContext.and.returnValue(of({
      ...centeredResponse,
      windowStart: 13,
      windowEnd: 20,
      hasLater: true,
      turns: [makeTurn(13, 'user', 'Turn 13'), makeTurn(20, 'assistant', 'Turn 20')]
    }));
    component.loadLater();
    expect(component.windowEnd).toBe(20);
    expect(component.hasLater).toBeTrue();
    expect(component.turns[component.turns.length - 1].index).toBe(20);
  });

  it('filters loaded turns by content and emits selectFile when observed', () => {
    component.entryId = 'entry-1';
    component.ngOnChanges({ entryId: new SimpleChange(undefined, 'entry-1', true) });

    component.filterText = 'Foo.java';
    expect(component.filteredTurns.map(t => t.index)).toEqual([9, 10]);

    const selected: string[] = [];
    component.selectFile.subscribe(fp => selected.push(fp));
    component.onClickTouchedFile('/repo/Foo.java');
    expect(selected).toEqual(['/repo/Foo.java']);
  });
});
