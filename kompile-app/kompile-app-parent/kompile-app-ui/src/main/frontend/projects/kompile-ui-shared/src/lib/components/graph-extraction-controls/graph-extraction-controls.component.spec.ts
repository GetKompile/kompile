/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import { of } from 'rxjs';
import { GraphExtractionControlsComponent } from './graph-extraction-controls.component';
import { GraphExtractionService } from '../../services/graph-extraction.service';

describe('GraphExtractionControlsComponent', () => {
  let fixture: ComponentFixture<GraphExtractionControlsComponent>;
  let component: GraphExtractionControlsComponent;
  let extractionSpy: jasmine.SpyObj<GraphExtractionService>;

  beforeEach(async () => {
    extractionSpy = jasmine.createSpyObj<GraphExtractionService>('GraphExtractionService', [
      'getConfig',
      'updateConfig',
      'resetConfig',
      'getStatus',
      'getSchemaModes',
      'getSchemaPresets',
      'applySchemaPreset',
      'getSuggestedEntityTypes',
      'getSuggestedRelationshipTypes',
      'getModelProviders',
      'getFallbackConfig',
      'updateFallbackConfig'
    ]);

    extractionSpy.getConfig.and.returnValue(of({
      batchSize: 12,
      schemaEnforcement: 'GUIDED',
      entityTypes: ['Person', 'Organization'],
      relationshipTypes: ['WORKS_FOR'],
      extractionModelProvider: 'default',
      deduplicationEnabled: true,
      similarityThreshold: 0.85
    }));
    extractionSpy.updateConfig.and.callFake(cfg => of(cfg));
    extractionSpy.resetConfig.and.returnValue(of({ batchSize: 10, schemaEnforcement: 'OPEN', entityTypes: [], relationshipTypes: [] }));
    extractionSpy.getStatus.and.returnValue(of({ enabled: true, batchSize: 12, schemaEnforcement: 'GUIDED', neo4jEnabled: false, neo4jConnected: false }));
    extractionSpy.getSchemaModes.and.returnValue(of([
      { value: 'OPEN', label: 'Open', description: 'Discover any type' },
      { value: 'GUIDED', label: 'Guided', description: 'Prefer schema types' }
    ]));
    extractionSpy.getSchemaPresets.and.returnValue(of([{ id: 'enterprise', name: 'Enterprise Knowledge' }]));
    extractionSpy.applySchemaPreset.and.returnValue(of({
      presetId: 'enterprise',
      config: { schemaEnforcement: 'STRICT', entityTypes: ['Department', 'Employee'], relationshipTypes: ['MANAGES'] }
    }));
    extractionSpy.getSuggestedEntityTypes.and.returnValue(of(['Person', 'Organization', 'Project']));
    extractionSpy.getSuggestedRelationshipTypes.and.returnValue(of(['WORKS_FOR', 'OWNS']));
    extractionSpy.getModelProviders.and.returnValue(of([{ id: 'openai', name: 'OpenAI', available: true, models: [{ id: 'gpt-4o', name: 'GPT-4o' }] }]));
    extractionSpy.getFallbackConfig.and.returnValue(of({
      fallbackEnabled: true,
      fallbackOnTimeouts: true,
      extractionTimeoutSeconds: 120,
      providerOrder: ['openai'],
      availableProviders: [{ id: 'openai', description: 'OpenAI', available: true }]
    }));
    extractionSpy.updateFallbackConfig.and.callFake(cfg => of({
      fallbackEnabled: !!cfg.fallbackEnabled,
      fallbackOnTimeouts: !!cfg.fallbackOnTimeouts,
      extractionTimeoutSeconds: cfg.extractionTimeoutSeconds ?? 120,
      providerOrder: cfg.providerOrder ?? ['openai']
    }));

    await TestBed.configureTestingModule({
      imports: [GraphExtractionControlsComponent, NoopAnimationsModule],
      providers: [{ provide: GraphExtractionService, useValue: extractionSpy }]
    }).compileComponents();

    fixture = TestBed.createComponent(GraphExtractionControlsComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('loads extraction settings, appends suggested types, and saves updated config', () => {
    expect(extractionSpy.getConfig).toHaveBeenCalled();
    expect(component.entityTypesText).toBe('Person, Organization');

    component.addSuggestedEntityType('Project');
    component.saveConfig();
    expect(extractionSpy.updateConfig).toHaveBeenCalledWith(jasmine.objectContaining({
      entityTypes: ['Person', 'Organization', 'Project']
    }));
  });

  it('applies a selected domain schema preset', () => {
    component.selectedPresetId = 'enterprise';
    component.applySelectedPreset();
    expect(extractionSpy.applySchemaPreset).toHaveBeenCalledWith('enterprise');
    expect(component.activePresetId).toBe('enterprise');
    expect(component.entityTypesText).toBe('Department, Employee');
  });
});
