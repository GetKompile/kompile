/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
import { TestBed } from '@angular/core/testing';
import { WebGpuSetupGuideComponent, detectBrowserFamily } from './webgpu-setup-guide.component';

describe('WebGpuSetupGuideComponent', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [WebGpuSetupGuideComponent]
    }).compileComponents();
  });

  it('auto-selects browser-flag tab on Chrome and uses dynamic origin with zero hardcoding', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://10.20.30.40:8081';
    comp.hostOverride = '10.20.30.40:8081';
    comp.userAgentOverride = 'Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36';
    fixture.detectChanges();

    expect(comp.activeMethod).toBe('browser-flag');
    expect(comp.chromiumFlagsUrl).toBe('chrome://flags/#unsafely-treat-insecure-origin-as-secure');
    expect(comp.currentOrigin).toBe('http://10.20.30.40:8081');
    expect(comp.connectCommand).toBe('kompile web connect 10.20.30.40:8081');
    expect(comp.sshTunnelCommand).toContain('10.20.30.40');
  });

  it('auto-selects localhost-tunnel tab on Firefox', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://my-lan-host.local:8081';
    comp.hostOverride = 'my-lan-host.local:8081';
    comp.userAgentOverride = 'Mozilla/5.0 Gecko/20100101 Firefox/135.0';
    fixture.detectChanges();

    expect(comp.activeMethod).toBe('localhost-tunnel');
    expect(comp.connectCommand).toBe('kompile web connect my-lan-host.local:8081');
  });

  it('detects browser families accurately', () => {
    expect(detectBrowserFamily('Mozilla/5.0 Edg/131.0.0.0 Chrome/131.0')).toBe('edge');
    expect(detectBrowserFamily('Mozilla/5.0 Firefox/135.0')).toBe('firefox');
    expect(detectBrowserFamily('Mozilla/5.0 Version/18.0 Safari/605.1.15')).toBe('safari');
    expect(detectBrowserFamily('Mozilla/5.0 Chrome/131.0.0.0 Safari/537.36')).toBe('chrome');
  });
});
