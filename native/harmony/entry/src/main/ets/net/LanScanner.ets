import { http, connection } from '@kit.NetworkKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { HubHealth, ScanCandidate } from '../model/Models';

/**
 * 局域网 Hub 扫描（M1）：
 * - 通过 connection.getDefaultNetSync + getConnectionPropertiesSync 取本机 IPv4（需 GET_NETWORK_INFO）
 * - 只扫 RFC1918 私网 /24，跳过 loopback 与本机 IP
 * - 并发 32 个 HTTP 探针，只请求 GET http://<ip>:9119/hub/health（不带 Cookie/凭据）
 * - 以应答 JSON 的 ok===true && hub===true 判真
 * - 单探针 750ms 超时，整体 6000ms 超时，可取消（ScanToken.cancel() 会 destroy 在途请求）
 * - 不向未确认地址发送任何业务请求
 */

export enum ScanStatus {
  OK = 'ok',
  NO_NETWORK = 'no_network',
  TIMEOUT = 'timeout',
  CANCELLED = 'cancelled'
}

export interface LocalNetworkInfo {
  available: boolean;
  ip: string;
  /** 形如 "192.168.1." 的 /24 前缀 */
  prefix: string;
  message: string;
}

export interface ScanResult {
  status: ScanStatus;
  localIp: string;
  prefix: string;
  candidates: ScanCandidate[];
  scanned: number;
  total: number;
  /** 状态说明（无网络/错误时给 UI 用） */
  message: string;
}

export interface ScanOptions {
  port?: number;
  concurrency?: number;
  probeTimeoutMs?: number;
  totalTimeoutMs?: number;
  token?: ScanToken;
  onProgress?: (done: number, total: number, found: number) => void;
  onFound?: (candidate: ScanCandidate) => void;
}

export class ScanToken {
  cancelled: boolean = false;
  private listeners: Array<() => void> = [];

  cancel(): void {
    if (this.cancelled) {
      return;
    }
    this.cancelled = true;
    const list: Array<() => void> = this.listeners;
    this.listeners = [];
    for (let i = 0; i < list.length; i++) {
      try {
        list[i]();
      } catch (err) {
        // ignore listener failure
      }
    }
  }

  addCancelListener(callback: () => void): void {
    if (this.cancelled) {
      try {
        callback();
      } catch (err) {
        // ignore
      }
      return;
    }
    this.listeners.push(callback);
  }
}

interface ResolvedScanOptions {
  port: number;
  concurrency: number;
  probeTimeoutMs: number;
  totalTimeoutMs: number;
  token: ScanToken;
  onProgress?: (done: number, total: number, found: number) => void;
  onFound?: (candidate: ScanCandidate) => void;
}

function parseIpv4(ip: string): number[] | null {
  const parts: string[] = ip.split('.');
  if (parts.length !== 4) {
    return null;
  }
  const nums: number[] = [];
  for (let i = 0; i < parts.length; i++) {
    const part: string = parts[i];
    if (!/^\d{1,3}$/.test(part)) {
      return null;
    }
    const n: number = Number(part);
    if (Number.isNaN(n) || n < 0 || n > 255) {
      return null;
    }
    nums.push(n);
  }
  return nums;
}

/** 是否 RFC1918 私网 IPv4（排除 loopback）。 */
export function isPrivateIpv4(ip: string): boolean {
  const nums: number[] | null = parseIpv4(ip);
  if (nums === null) {
    return false;
  }
  if (nums[0] === 127) {
    return false;
  }
  if (nums[0] === 10) {
    return true;
  }
  if (nums[0] === 172 && nums[1] >= 16 && nums[1] <= 31) {
    return true;
  }
  if (nums[0] === 192 && nums[1] === 168) {
    return true;
  }
  return false;
}

function ipSortValue(ip: string): number {
  const nums: number[] | null = parseIpv4(ip);
  if (nums === null) {
    return 0;
  }
  return ((nums[0] * 256 + nums[1]) * 256 + nums[2]) * 256 + nums[3];
}

export class LanScanner {
  static readonly DEFAULT_PORT: number = 9119;
  static readonly DEFAULT_CONCURRENCY: number = 32;
  static readonly DEFAULT_PROBE_TIMEOUT_MS: number = 750;
  static readonly DEFAULT_TOTAL_TIMEOUT_MS: number = 6000;

  /**
   * 取本机默认网络的 IPv4（只接受 RFC1918 私网地址）。
   * 无网络 / 非 WiFi（例如蜂窝公网 IP）/ 权限不足 / 仅 loopback 都返回 available=false。
   */
  static getLocalIpv4(): LocalNetworkInfo {
    try {
      const handle: connection.NetHandle = connection.getDefaultNetSync();
      if (handle === undefined || handle === null || handle.netId === 0) {
        return {
          available: false,
          ip: '',
          prefix: '',
          message: '未检测到可用网络（无 Wi-Fi），无法自动扫描，请手动填写地址'
        };
      }
      const props: connection.ConnectionProperties = connection.getConnectionPropertiesSync(handle);
      const links: connection.LinkAddress[] = props.linkAddresses;
      if (links === undefined || links === null || links.length === 0) {
        return {
          available: false,
          ip: '',
          prefix: '',
          message: '当前网络没有可用的局域网地址（可能使用蜂窝网络），请连接 Wi-Fi 或手动填写地址'
        };
      }
      let foundIp: string = '';
      for (let i = 0; i < links.length; i++) {
        const link: connection.LinkAddress = links[i];
        if (link === undefined || link === null || link.address === undefined || link.address === null) {
          continue;
        }
        const raw: string = link.address.address;
        if (typeof raw !== 'string' || raw.indexOf(':') >= 0) {
          continue;
        }
        const family: number = link.address.family !== undefined ? link.address.family : 1;
        if (family !== 1) {
          continue;
        }
        if (isPrivateIpv4(raw)) {
          foundIp = raw;
          break;
        }
      }
      if (foundIp.length === 0) {
        return {
          available: false,
          ip: '',
          prefix: '',
          message: '未发现私网 IPv4 地址（可能未连接 Wi-Fi），请连接与电脑相同的 Wi-Fi 或手动填写地址'
        };
      }
      const nums: number[] | null = parseIpv4(foundIp);
      if (nums === null) {
        return {
          available: false,
          ip: '',
          prefix: '',
          message: '本机 IPv4 地址无效，请手动填写电脑地址'
        };
      }
      const prefix: string = nums[0].toString() + '.' + nums[1].toString() + '.' + nums[2].toString() + '.';
      return {
        available: true,
        ip: foundIp,
        prefix: prefix,
        message: ''
      };
    } catch (err) {
      const e: BusinessError = err as BusinessError;
      const code: number = e.code !== undefined ? e.code : 0;
      let message: string = '无法获取本机网络信息，请手动填写地址';
      if (code === 201) {
        message = '缺少网络信息权限（GET_NETWORK_INFO），无法自动扫描，请手动填写地址';
      }
      return {
        available: false,
        ip: '',
        prefix: '',
        message: message
      };
    }
  }

  private static resolveOptions(options?: ScanOptions): ResolvedScanOptions {
    if (options === undefined || options === null) {
      const defaults: ResolvedScanOptions = {
        port: LanScanner.DEFAULT_PORT,
        concurrency: LanScanner.DEFAULT_CONCURRENCY,
        probeTimeoutMs: LanScanner.DEFAULT_PROBE_TIMEOUT_MS,
        totalTimeoutMs: LanScanner.DEFAULT_TOTAL_TIMEOUT_MS,
        token: new ScanToken()
      };
      return defaults;
    }
    const resolved: ResolvedScanOptions = {
      port: options.port !== undefined ? options.port : LanScanner.DEFAULT_PORT,
      concurrency: options.concurrency !== undefined ? options.concurrency : LanScanner.DEFAULT_CONCURRENCY,
      probeTimeoutMs: options.probeTimeoutMs !== undefined ? options.probeTimeoutMs :
        LanScanner.DEFAULT_PROBE_TIMEOUT_MS,
      totalTimeoutMs: options.totalTimeoutMs !== undefined ? options.totalTimeoutMs :
        LanScanner.DEFAULT_TOTAL_TIMEOUT_MS,
      token: options.token !== undefined ? options.token : new ScanToken(),
      onProgress: options.onProgress,
      onFound: options.onFound
    };
    if (resolved.concurrency < 1) {
      resolved.concurrency = 1;
    }
    if (resolved.concurrency > 64) {
      resolved.concurrency = 64;
    }
    return resolved;
  }

  static async scan(options?: ScanOptions): Promise<ScanResult> {
    const opts: ResolvedScanOptions = LanScanner.resolveOptions(options);
    const token: ScanToken = opts.token;
    const net: LocalNetworkInfo = LanScanner.getLocalIpv4();
    if (!net.available) {
      const empty: ScanResult = {
        status: ScanStatus.NO_NETWORK,
        localIp: '',
        prefix: '',
        candidates: [],
        scanned: 0,
        total: 0,
        message: net.message
      };
      return empty;
    }

    const ips: string[] = [];
    for (let i = 1; i <= 254; i++) {
      const ip: string = net.prefix + i.toString();
      if (ip === net.ip) {
        continue;
      }
      ips.push(ip);
    }
    const total: number = ips.length;

    let stopped: boolean = false;
    let timedOut: boolean = false;
    let next: number = 0;
    let done: number = 0;
    let foundCount: number = 0;
    const active: http.HttpRequest[] = [];
    const unique: Map<string, boolean> = new Map<string, boolean>();
    const found: ScanCandidate[] = [];

    const stopAll = (): void => {
      const list: http.HttpRequest[] = active.slice();
      for (let i = 0; i < list.length; i++) {
        try {
          list[i].destroy();
        } catch (err) {
          // ignore
        }
      }
    };

    token.addCancelListener(() => {
      stopped = true;
      stopAll();
    });

    const probe = async (ip: string): Promise<void> => {
      if (stopped || token.cancelled) {
        return;
      }
      const client: http.HttpRequest = http.createHttp();
      active.push(client);
      const url: string = 'http://' + ip + ':' + opts.port.toString() + '/hub/health';
      // 扫描探针不带 Cookie，只带 Accept；只访问公开的 /hub/health
      const headers: Record<string, string> = {
        'Accept': 'application/json'
      };
      const httpOptions: http.HttpRequestOptions = {
        method: http.RequestMethod.GET,
        header: headers,
        connectTimeout: opts.probeTimeoutMs,
        readTimeout: opts.probeTimeoutMs,
        expectDataType: http.HttpDataType.STRING,
        usingCache: false
      };
      const startedAt: number = Date.now();
      try {
        const response: http.HttpResponse = await client.request(url, httpOptions);
        if (stopped || token.cancelled) {
          return;
        }
        if (response.responseCode !== 200 || typeof response.result !== 'string') {
          return;
        }
        let health: HubHealth | null = null;
        try {
          health = JSON.parse(response.result) as HubHealth;
        } catch (parseErr) {
          health = null;
        }
        if (health === null || health === undefined) {
          return;
        }
        if (health.ok === true && health.hub === true) {
          const candidate: ScanCandidate = {
            ip: ip,
            url: 'http://' + ip + ':' + opts.port.toString(),
            machine: typeof health.machine === 'string' ? health.machine : '',
            name: typeof health.name === 'string' ? health.name : '',
            version: typeof health.version === 'string' ? health.version : '',
            latencyMs: Date.now() - startedAt
          };
          if (!unique.has(candidate.url)) {
            unique.set(candidate.url, true);
            found.push(candidate);
            foundCount++;
            if (!stopped && opts.onFound !== undefined) {
              opts.onFound(candidate);
            }
          }
        }
      } catch (err) {
        // 未响应/连接被拒/超时都是扫描常态，忽略
      } finally {
        const idx: number = active.indexOf(client);
        if (idx >= 0) {
          active.splice(idx, 1);
        }
        try {
          client.destroy();
        } catch (err) {
          // ignore
        }
        done++;
        if (!stopped && opts.onProgress !== undefined) {
          opts.onProgress(done, total, foundCount);
        }
      }
    };

    const worker = async (): Promise<void> => {
      while (!stopped && !token.cancelled) {
        const idx: number = next;
        next++;
        if (idx >= ips.length) {
          break;
        }
        await probe(ips[idx]);
      }
    };

    const workers: Promise<void>[] = [];
    for (let w = 0; w < opts.concurrency; w++) {
      workers.push(worker());
    }
    let timer: number = -1;
    const timeoutPromise: Promise<void> = new Promise<void>((resolve: () => void) => {
      timer = setTimeout(() => {
        if (!stopped) {
          timedOut = true;
          stopped = true;
          stopAll();
        }
        resolve();
      }, opts.totalTimeoutMs);
    });
    const allWorkers: Promise<void> = Promise.all(workers).then((_results: void[]) => {
      // 只为把 Promise<void[]> 归一化成 Promise<void>
    });
    const racers: Promise<void>[] = [allWorkers, timeoutPromise];
    await Promise.race(racers);
    const wasCancelled: boolean = token.cancelled;
    if (!timedOut) {
      stopped = true;
    }
    if (timer !== -1) {
      clearTimeout(timer);
    }
    stopAll();

    // 去重 + 排序（按 IPv4 数值，再按 url）
    const deduped: ScanCandidate[] = [];
    const seen: Map<string, boolean> = new Map<string, boolean>();
    for (let i = 0; i < found.length; i++) {
      if (!seen.has(found[i].url)) {
        seen.set(found[i].url, true);
        deduped.push(found[i]);
      }
    }
    deduped.sort((a: ScanCandidate, b: ScanCandidate): number => {
      const diff: number = ipSortValue(a.ip) - ipSortValue(b.ip);
      if (diff !== 0) {
        return diff;
      }
      return a.url < b.url ? -1 : (a.url > b.url ? 1 : 0);
    });

    let status: ScanStatus = ScanStatus.OK;
    let message: string = '';
    if (wasCancelled) {
      status = ScanStatus.CANCELLED;
      message = '已取消扫描，可手动填写地址';
    } else if (timedOut) {
      status = ScanStatus.TIMEOUT;
      message = deduped.length > 0 ? '扫描超时，已发现部分电脑' : '扫描超时，请重试或手动填写地址';
    } else if (deduped.length === 0) {
      message = '未发现局域网内的 Hub，请确认电脑已启动 Hub 并与手机在同一 Wi-Fi';
    }

    const result: ScanResult = {
      status: status,
      localIp: net.ip,
      prefix: net.prefix,
      candidates: deduped,
      scanned: done,
      total: total,
      message: message
    };
    return result;
  }
}
