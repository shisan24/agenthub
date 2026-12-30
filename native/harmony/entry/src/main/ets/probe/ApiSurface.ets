import { http, webSocket, socket, connection, mdns } from '@kit.NetworkKit';
import { notificationManager } from '@kit.NotificationKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { preferences, relationalStore } from '@kit.ArkData';
import { asset } from '@kit.AssetStoreKit';
import { picker, fileIo } from '@kit.CoreFileKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { audio } from '@kit.AudioKit';
import { media } from '@kit.MediaKit';
import { common, wantAgent } from '@kit.AbilityKit';
import { systemShare } from '@kit.ShareKit';
import { speechRecognizer } from '@kit.CoreSpeechKit';

/**
 * 编译期能力探针：只引用符号和类型，不发请求、不申请权限、不注册回调。
 * 目的：让 ArkTS 编译器对 AgentHub 鸿蒙端要用到的原生能力做一次真实的存在性检查。
 * 运行期行为全部未验证（见 docs/spike-harmony.md）。
 */

// 类型级引用：确认这些类型名在 SDK 中存在。
type TcpConnectOptions = socket.TCPConnectOptions;
type UdpSendOptions = socket.UDPSendOptions;
type ConnProps = connection.ConnectionProperties;
type WsRequestOptions = webSocket.WebSocketRequestOptions;
type DocSelectOptions = picker.DocumentSelectOptions;
type MultiFormData = http.MultiFormData;
type RdbConfig = relationalStore.StoreConfig;
type ShareOptions = systemShare.ShareControllerOptions;
type ShareDataClass = systemShare.SharedData;
type ShareRecord = systemShare.SharedRecord;
type SpeechParams = speechRecognizer.CreateEngineParams;

export function apiSurfaceReport(): string {
  const checks: string[] = [
    `http.createHttp=${typeof http.createHttp}`,
    `webSocket.createWebSocket=${typeof webSocket.createWebSocket}`,
    `socket.TCPSocket=${typeof socket.constructTCPSocketInstance}`,
    `socket.UDPSocket=${typeof socket.constructUDPSocketInstance}`,
    `connection.getDefaultNet=${typeof connection.getDefaultNet}`,
    `connection.getConnectionProperties=${typeof connection.getConnectionProperties}`,
    `mdns.createDiscoveryService=${typeof mdns.createDiscoveryService}`,
    `notificationManager.requestEnableNotification=${typeof notificationManager.requestEnableNotification}`,
    `notificationManager.publish=${typeof notificationManager.publish}`,
    `backgroundTaskManager.startBackgroundRunning=${typeof backgroundTaskManager.startBackgroundRunning}`,
    `preferences.getPreferences=${typeof preferences.getPreferences}`,
    `relationalStore.getRdbStore=${typeof relationalStore.getRdbStore}`,
    `asset.add=${typeof asset.add}`,
    `pasteboard.getSystemPasteboard=${typeof pasteboard.getSystemPasteboard}`,
    `audio.createAudioCapturer=${typeof audio.createAudioCapturer}`,
    `media.createAVRecorder=${typeof media.createAVRecorder}`,
    `speechRecognizer.createEngine=${typeof speechRecognizer.createEngine}`,
    `wantAgent.getWantAgent=${typeof wantAgent.getWantAgent}`,
    `fileIo.openSync=${typeof fileIo.openSync}`
  ];
  return checks.join(' | ');
}

/** 仅用于类型检查，不被调用。返回对象只为把各类型名钉在编译路径上。 */
export function typeProbe(context: common.UIAbilityContext): string {
  const tcpOptions: socket.TCPConnectOptions = {
    address: { address: '127.0.0.1', port: 9119, family: 1 },
    timeout: 300
  };
  const wsOptions: webSocket.WebSocketRequestOptions = {
    header: {},
    pingInterval: 30000,
    pongTimeout: 5000
  };
  const docOptions: picker.DocumentSelectOptions = {
    maxSelectNumber: 1
  };
  const multiForm: http.MultiFormData = {
    name: 'file',
    contentType: 'application/octet-stream',
    remoteFileName: 'probe.bin',
    data: new ArrayBuffer(0)
  };
  const rdbConfig: relationalStore.StoreConfig = {
    name: 'agenthub.db',
    securityLevel: relationalStore.SecurityLevel.S1
  };
  // SharedData 是类：new SharedData(record) + addRecord()，不是对象字面量（实测编译报错）。
  const shareData: systemShare.SharedData = new systemShare.SharedData({
    utd: 'general.plain-text',
    content: 'AgentHub'
  });
  shareData.addRecord({ utd: 'general.plain-text', content: 'second record' });
  const docPicker: picker.DocumentViewPicker = new picker.DocumentViewPicker(context);
  const shareController: systemShare.ShareController = new systemShare.ShareController(shareData);
  const shareOptions: systemShare.ShareControllerOptions = {
    previewMode: systemShare.SharePreviewMode.DEFAULT,
    selectionMode: systemShare.SelectionMode.SINGLE
  };
  const speechParams: speechRecognizer.CreateEngineParams = {
    language: 'zh-CN',
    online: 1
  };
  const bgMode: backgroundTaskManager.BackgroundMode = backgroundTaskManager.BackgroundMode.DATA_TRANSFER;
  const assetTag: number = asset.Tag.SECRET;
  const wsObj: webSocket.WebSocket = webSocket.createWebSocket();
  const tcpObj: socket.TCPSocket = socket.constructTCPSocketInstance();
  const udpObj: socket.UDPSocket = socket.constructUDPSocketInstance();
  const httpObj: http.HttpRequest = http.createHttp();
  // 只引用，不执行任何系统调用（本函数不会被调用）。
  const marker: string = `${tcpOptions.timeout} ${wsOptions.pingInterval} ${docOptions.maxSelectNumber} ` +
    `${rdbConfig.name} ${shareData.getRecords().length} ${shareOptions.selectionMode} ${speechParams.language} ${bgMode} ${assetTag} ` +
    `${wsObj !== undefined} ${tcpObj !== undefined} ${udpObj !== undefined} ${httpObj !== undefined} ${context.abilityInfo.name} ` +
    `${docPicker !== undefined} ${shareController !== undefined} ${multiForm.name} ${docOptions.maxSelectNumber}`;
  return marker;
}
