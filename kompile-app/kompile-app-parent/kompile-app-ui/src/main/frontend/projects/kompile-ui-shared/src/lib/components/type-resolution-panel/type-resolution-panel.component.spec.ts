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
import { MatDialog } from '@angular/material/dialog';
import { of } from 'rxjs';
import { TypeResolutionPanelComponent } from './type-resolution-panel.component';
import { EntityResolutionService } from '../../services/entity-resolution.service';

describe('TypeResolutionPanelComponent', () => {
  let fixture: ComponentFixture<TypeResolutionPanelComponent>;
  let component: TypeResolutionPanelComponent;
  let erSpy: jasmine.SpyObj<EntityResolutionService>;
  let dialogSpy: jasmine.SpyObj<MatDialog>;

  beforeEach(async () => {
    erSpy = jasmine.createSpyObj<EntityResolutionService>('EntityResolutionService', [
      'getTypeHierarchy',
      'previewTypeHierarchy',
      'compactAdvanced',
      'getIdentifierCollisions',
      'materializeIdentifiers'
    ]);
    dialogSpy = jasmine.createSpyObj<MatDialog>('MatDialog', ['open']);
    dialogSpy.open.and.returnValue({ afterClosed: () => of({ merged: false, mergeCount: 0 }) } as any);

    erSpy.getTypeHierarchy.and.returnValue(of({
      defaultHierarchy: { Subsidiary: 'Organization', Vendor: 'Organization' },
      builtInCompatiblePairs: ['Organization:Company'],
      effectiveCompatiblePairs: ['Organization:Company'],
      effectiveEligibleTypes: ['Organization', 'Subsidiary', 'Vendor']
    }));
    erSpy.getIdentifierCollisions.and.returnValue(of({
      collisionCount: 1,
      collisions: [{ kind: 'GTIN', value: '0012345678905', entityNodeIds: ['n1', 'n2'], entityTitles: ['Widget A', 'Widget B'] }]
    }));
    erSpy.previewTypeHierarchy.and.returnValue(of({
      inputHierarchy: { Contractor: 'Person' },
      inputCustomPairs: ['Vendor:Supplier'],
      effectiveHierarchy: { Subsidiary: 'Organization', Contractor: 'Person' },
      effectiveCompatiblePairs: ['Organization:Company', 'Vendor:Supplier'],
      effectiveEligibleTypes: ['Organization', 'Person', 'Contractor']
    }));
    erSpy.materializeIdentifiers.and.returnValue(of({
      identifierNodes: 12,
      resolveEdges: 14,
      collisions: []
    }));
    erSpy.compactAdvanced.and.returnValue(of({
      originalEntityCount: 10,
      finalEntityCount: 8,
      entitiesMerged: 2,
      edgesRedirected: 3,
      componentsFound: 2,
      elapsedMs: 12,
      decisions: []
    }));

    await TestBed.configureTestingModule({
      imports: [TypeResolutionPanelComponent, NoopAnimationsModule],
      providers: [
        { provide: EntityResolutionService, useValue: erSpy }
      ]
    }).overrideComponent(TypeResolutionPanelComponent, {
      set: {
        providers: [{ provide: MatDialog, useValue: dialogSpy }]
      }
    }).compileComponents();

    fixture = TestBed.createComponent(TypeResolutionPanelComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();
  });

  it('loads canonical type hierarchy and identifier collisions on init', () => {
    expect(erSpy.getTypeHierarchy).toHaveBeenCalled();
    expect(erSpy.getIdentifierCollisions).toHaveBeenCalled();
    expect(component.hierarchyRows.length).toBe(2);
    expect(component.collisions.length).toBe(1);
    expect((fixture.nativeElement as HTMLElement).textContent || '').toContain('0012345678905');
  });

  it('previews custom type hierarchy overrides and launches compaction dialog', () => {
    component.customHierarchyInput = 'Contractor=Person';
    component.customPairsInput = 'Vendor:Supplier';
    component.runHierarchyPreview();

    expect(erSpy.previewTypeHierarchy).toHaveBeenCalledWith(jasmine.objectContaining({
      typeHierarchy: { Contractor: 'Person' },
      customCompatibleTypePairs: ['Vendor:Supplier']
    }));
    expect(component.previewRows.length).toBe(2);

    component.openCompactionDialog();
    expect(dialogSpy.open).toHaveBeenCalled();
  });

  it('adds structured subtype rules and runs duplicate cleanup with them', () => {
    component.newChildType = 'Consultant';
    component.newParentType = 'Person';
    component.addCustomMapping();
    component.newPairA = 'Client';
    component.newPairB = 'Organization';
    component.addCustomPair();

    component.applyRulesAndCompact();

    expect(erSpy.compactAdvanced).toHaveBeenCalledWith(jasmine.objectContaining({
      crossTypeMerging: true,
      typeHierarchy: { Consultant: 'Person' },
      customCompatibleTypePairs: ['Client:Organization']
    }));
    expect(component.compactResult?.entitiesMerged).toBe(2);
  });
});
