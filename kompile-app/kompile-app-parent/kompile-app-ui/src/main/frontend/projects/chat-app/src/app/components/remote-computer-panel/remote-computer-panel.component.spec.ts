import { ComponentFixture, TestBed } from '@angular/core/testing';
import { HttpClientTestingModule, HttpTestingController } from '@angular/common/http/testing';
import { NoopAnimationsModule } from '@angular/platform-browser/animations';
import {
  CapturedScreenshotAttachment,
  RemoteComputerPanelComponent
} from './remote-computer-panel.component';

describe('RemoteComputerPanelComponent', () => {
  let fixture: ComponentFixture<RemoteComputerPanelComponent>;
  let component: RemoteComputerPanelComponent;
  let httpMock: HttpTestingController;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [RemoteComputerPanelComponent, HttpClientTestingModule, NoopAnimationsModule]
    }).compileComponents();

    httpMock = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(RemoteComputerPanelComponent);
    component = fixture.componentInstance;
    fixture.detectChanges();

    const statusReq = httpMock.expectOne('/api/agents/chat/computer/status');
    statusReq.flush({
      ok: true,
      target: 'local',
      backend: 'docker:sandbox',
      available: true,
      sandboxed: true,
      screenWidth: 1280,
      screenHeight: 720
    });
    const peersReq = httpMock.expectOne('/api/agents/chat/sources/peers');
    peersReq.flush({
      ok: true,
      localHostname: 'devbox',
      peers: [
        { name: 'workstation', remoteHostname: 'win-rig', address: 'tls://192.168.1.50:9443' },
        { name: 'self-host', selfPeer: true },
        { name: 'inbound-only', inboundOnly: true }
      ]
    });
    fixture.detectChanges();
  });

  afterEach(() => {
    httpMock.verify();
  });

  it('captures a screenshot and emits an image attachment for chat', () => {
    component.takeScreenshot();
    const shotReq = httpMock.expectOne('/api/agents/chat/computer/screenshot');
    expect(shotReq.request.method).toBe('POST');
    shotReq.flush({
      ok: true,
      target: 'local',
      backend: 'docker:sandbox',
      available: true,
      image: {
        mimeType: 'image/png',
        dataUrl: 'data:image/png;base64,iVBORw0KGgo=',
        width: 1280,
        height: 720
      }
    });
    fixture.detectChanges();

    expect(component.currentImage?.dataUrl).toBe('data:image/png;base64,iVBORw0KGgo=');

    const emitted: CapturedScreenshotAttachment[] = [];
    component.attachScreenshot.subscribe(att => emitted.push(att));
    component.attachCurrentScreenshot();

    expect(emitted.length).toBe(1);
    expect(emitted[0].mimeType).toBe('image/png');
    expect(emitted[0].base64Data).toBe('iVBORw0KGgo=');
    expect(emitted[0].previewUrl).toBe('data:image/png;base64,iVBORw0KGgo=');
  });

  it('blocks input actions until interactiveMode is enabled, then sends confirmed action with peer', () => {
    component.currentImage = {
      mimeType: 'image/png',
      dataUrl: 'data:image/png;base64,iVBORw0KGgo=',
      width: 1280,
      height: 720
    };
    component.peerName = 'workstation';
    fixture.detectChanges();

    component.sendKey('Return');
    httpMock.expectNone('/api/agents/chat/computer/action');

    component.interactiveMode = true;
    component.sendKey('Return');
    const actionReq = httpMock.expectOne('/api/agents/chat/computer/action');
    expect(actionReq.request.body).toEqual({
      action: 'key',
      key: 'Return',
      peer: 'workstation',
      record: undefined,
      confirm: true,
      withScreenshot: true
    });
    actionReq.flush({
      ok: true,
      output: 'Pressed Return',
      image: {
        mimeType: 'image/png',
        dataUrl: 'data:image/png;base64,AAAA',
        width: 1280,
        height: 720
      }
    });
    expect(component.currentImage?.dataUrl).toBe('data:image/png;base64,AAAA');
  });

  it('switches to persistent MJPEG live stream with fps/peer/record and skips redundant action screenshot', () => {
    component.peerName = 'workstation';
    component.streamFps = 8;
    component.recordEnabled = true;
    component.onRecordToggle(true);
    expect(component.activeRecordId).toContain('peer-workstation-');

    component.liveStreamActive = true;
    component.onLiveStreamToggle(true);
    expect(component.activeStreamUrl).toContain('/api/agents/chat/computer/stream?');
    expect(component.activeStreamUrl).toContain('fps=8');
    expect(component.activeStreamUrl).toContain('peer=workstation');
    expect(component.activeStreamUrl).toContain('record=' + component.activeRecordId);

    component.interactiveMode = true;
    component.sendKey('Tab');
    const actionReq = httpMock.expectOne('/api/agents/chat/computer/action');
    expect(actionReq.request.body.withScreenshot).toBeFalse();
    expect(actionReq.request.body.record).toBe(component.activeRecordId);
    actionReq.flush({ ok: true, output: 'Pressed Tab' });
  });

  it('loads saved replays, scrubs steps, and computes red click crosshair coordinates', () => {
    component.switchMode('replay');
    const listReq = httpMock.expectOne('/api/agents/chat/computer/replays');
    listReq.flush({
      ok: true,
      recordings: [{ recordingId: 'agent-s1', eventCount: 2, uniqueFrames: 1 }]
    });

    const showReq = httpMock.expectOne('/api/agents/chat/computer/replays/agent-s1');
    showReq.flush({
      ok: true,
      meta: { recordingId: 'agent-s1', eventCount: 2, uniqueFrames: 1 },
      events: [
        { seq: 1, tsMs: 1000, source: 'agent', action: 'screenshot', frameFile: 'f-00001.jpg', width: 1280, height: 720 },
        { seq: 2, tsMs: 2000, source: 'agent', action: 'click', x: 500, y: 250, coordMode: 'normalized-1000', frameFile: 'f-00001.jpg', width: 1280, height: 720 }
      ]
    });
    fixture.detectChanges();

    expect(component.replayEvents.length).toBe(2);
    expect(component.activeReplayFrameUrl).toBe('/api/agents/chat/computer/replays/agent-s1/frames/f-00001.jpg');
    expect(component.activeReplayCrosshair).toBeNull();

    component.stepReplay(1);
    expect(component.replayIndex).toBe(1);
    expect(component.activeReplayCrosshair).toEqual({ xPct: 50, yPct: 25, label: '(500, 250)' });
  });

  it('populates paired-peer dropdown excluding self/inbound peers and supports custom peer fallback', () => {
    expect(component.pairedPeers.map(p => p.name)).toEqual(['workstation']);
    expect(component.peerSelectValue).toBe('');

    const statusEvents: boolean[] = [];
    component.statusChanged.subscribe(st => statusEvents.push(!!st.available));

    component.onPeerSelectChange('workstation');
    expect(component.peerName).toBe('workstation');
    expect(component.customPeerMode).toBeFalse();
    expect(component.peerSelectValue).toBe('workstation');

    const peerStatusReq = httpMock.expectOne('/api/agents/chat/computer/status?peer=workstation');
    peerStatusReq.flush({
      ok: true,
      target: 'workstation',
      backend: 'local-robot',
      available: true,
      screenWidth: 1920,
      screenHeight: 1080
    });
    expect(statusEvents).toEqual([true]);

    component.onPeerSelectChange('__custom__');
    expect(component.customPeerMode).toBeTrue();
    expect(component.peerSelectValue).toBe('__custom__');
  });

  it('loads and updates per-session computer permission and emits permissionChanged', () => {
    component.sessionId = 'sess_42';
    component.workspace = '/workspace/demo';
    const emitted: string[] = [];
    component.permissionChanged.subscribe(level => emitted.push(level));

    component.refreshPermission();
    const getReq = httpMock.expectOne('/api/agents/chat/computer/permission?sessionId=sess_42&workspace=/workspace/demo');
    expect(getReq.request.method).toBe('GET');
    getReq.flush({ ok: true, sessionId: 'sess_42', level: 'ask', persisted: false, managed: true });
    expect(component.permissionLevel).toBe('ask');
    expect(emitted).toEqual(['ask']);

    component.onPermissionChange('allow');
    const postReq = httpMock.expectOne('/api/agents/chat/computer/permission');
    expect(postReq.request.method).toBe('POST');
    expect(postReq.request.body).toEqual({
      sessionId: 'sess_42',
      workspace: '/workspace/demo',
      level: 'allow',
      confirm: true
    });
    postReq.flush({ ok: true, sessionId: 'sess_42', level: 'allow', persisted: true, managed: true });
    expect(component.permissionLevel).toBe('allow');
    expect(emitted).toEqual(['ask', 'allow']);
  });
});
