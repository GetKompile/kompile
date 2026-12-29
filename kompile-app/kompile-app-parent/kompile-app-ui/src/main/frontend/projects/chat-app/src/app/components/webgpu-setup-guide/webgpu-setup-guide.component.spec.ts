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
import {
  WebGpuSetupGuideComponent,
  detectBrowserFamily,
  detectBrowserProfile
} from './webgpu-setup-guide.component';

describe('WebGpuSetupGuideComponent', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [WebGpuSetupGuideComponent]
    }).compileComponents();
  });

  it('tailors instructions to Chrome on Linux with dynamic origin and Linux Vulkan hint', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://10.20.30.40:8081';
    comp.hostOverride = '10.20.30.40:8081';
    comp.userAgentOverride = 'Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0 Safari/537.36';
    comp.isBraveOverride = false;
    comp.expanded = true;
    fixture.detectChanges();

    expect(comp.profile.displayName).toBe('Chrome');
    expect(comp.profile.os).toBe('linux');
    expect(comp.activeMethod).toBe('browser-flag');
    expect(comp.chromiumFlagsUrl).toBe('chrome://flags/#unsafely-treat-insecure-origin-as-secure');
    expect(comp.orderedTabs[0].id).toBe('browser-flag');
    expect(fixture.nativeElement.querySelector('[data-testid="webgpu-linux-vulkan-hint"]')).toBeTruthy();
  });

  it('starts collapsed in compact chat mode and toggles open and closed on click', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.compact = true;
    comp.originOverride = 'http://10.20.30.40:8081';
    comp.userAgentOverride = 'Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0 Safari/537.36';
    comp.isBraveOverride = false;
    fixture.detectChanges();

    expect(comp.isExpanded).toBeFalse();
    expect(fixture.nativeElement.querySelector('[data-testid="webgpu-guide-body"]')).toBeNull();

    const toggleBtn: HTMLButtonElement = fixture.nativeElement.querySelector('[data-testid="webgpu-guide-toggle-btn"]');
    toggleBtn.click();
    fixture.detectChanges();
    expect(comp.isExpanded).toBeTrue();
    expect(fixture.nativeElement.querySelector('[data-testid="webgpu-guide-body"]')).toBeTruthy();

    toggleBtn.click();
    fixture.detectChanges();
    expect(comp.isExpanded).toBeFalse();
    expect(fixture.nativeElement.querySelector('[data-testid="webgpu-guide-body"]')).toBeNull();
  });

  it('uses edge://flags for Microsoft Edge on Windows and PowerShell terminal hint', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://10.20.30.40:8081';
    comp.hostOverride = '10.20.30.40:8081';
    comp.userAgentOverride = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0';
    comp.isBraveOverride = false;
    fixture.detectChanges();

    expect(comp.profile.displayName).toBe('Edge');
    expect(comp.chromiumFlagsUrl).toBe('edge://flags/#unsafely-treat-insecure-origin-as-secure');
    expect(comp.terminalName).toBe('PowerShell or Terminal');
  });

  it('detects Brave via navigator.brave hint even with a standard Chrome UA', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://10.20.30.40:8081';
    comp.hostOverride = '10.20.30.40:8081';
    comp.userAgentOverride = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/131.0.0.0 Safari/537.36';
    comp.isBraveOverride = true;
    fixture.detectChanges();

    expect(comp.profile.displayName).toBe('Brave');
    expect(comp.chromiumFlagsUrl).toBe('brave://flags/#unsafely-treat-insecure-origin-as-secure');
  });

  it('prioritizes Localhost Tunnel for Firefox desktop and explains Firefox has no HTTP flag', () => {
    const fixture = TestBed.createComponent(WebGpuSetupGuideComponent);
    const comp = fixture.componentInstance;
    comp.originOverride = 'http://my-lan-host.local:8081';
    comp.hostOverride = 'my-lan-host.local:8081';
    comp.userAgentOverride = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:135.0) Gecko/20100101 Firefox/135.0';
    comp.isBraveOverride = false;
    fixture.detectChanges();

    expect(comp.profile.displayName).toBe('Firefox');
    expect(comp.profile.supportsInsecureOriginFlag).toBeFalse();
    expect(comp.activeMethod).toBe('localhost-tunnel');
    expect(comp.orderedTabs[0].id).toBe('localhost-tunnel');
    expect(comp.connectCommand).toBe('kompile web connect my-lan-host.local:8081');
  });

  it('prioritizes HTTPS Gateway on iOS even for Chrome on iOS (WebKit)', () => {
    const profile = detectBrowserProfile(
      'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 CriOS/131.0 Mobile/15E148 Safari/604.1'
    );
    expect(profile.os).toBe('ios');
    expect(profile.isMobile).toBeTrue();
    expect(profile.supportsInsecureOriginFlag).toBeFalse();
    expect(profile.recommendedMethod).toBe('https-gateway');
  });

  it('supports Opera and Vivaldi flag schemes dynamically', () => {
    expect(detectBrowserProfile('Mozilla/5.0 Chrome/131.0 Safari/537.36 OPR/116.0').flagsUrl)
      .toBe('opera://flags/#unsafely-treat-insecure-origin-as-secure');
    expect(detectBrowserProfile('Mozilla/5.0 Chrome/131.0 Safari/537.36 Vivaldi/7.0').flagsUrl)
      .toBe('vivaldi://flags/#unsafely-treat-insecure-origin-as-secure');
    expect(detectBrowserFamily('Mozilla/5.0 Version/18.0 Safari/605.1.15')).toBe('safari');
  });
});
