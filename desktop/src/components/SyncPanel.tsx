import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import type { AppConfig, SyncStatusInfo } from "../types";

// Module-level monotonic ownership token so a delayed release from a previous unmount
// can NEVER clear `set_content_protected(true)` acquired by a subsequent remount.
let globalQrProtectionOwner = 0;

function scheduleReleaseProtectionAfterDomCommit(expectedOwner: number) {
  window.requestAnimationFrame(() => {
    window.requestAnimationFrame(() => {
      window.setTimeout(() => {
        if (globalQrProtectionOwner !== expectedOwner) return;
        void invoke("set_window_content_protected", {
          protected: false,
        }).catch(() => {});
      }, 200);
    });
  });
}

interface SyncPanelProps {
  config: AppConfig;
  syncStatus: SyncStatusInfo | null;
  onRefreshStatus: () => Promise<void>;
  onUpdateConfig: (next: AppConfig) => Promise<void>;
  onRegenerateToken: () => Promise<void>;
  onCopyPairingCode: () => Promise<void>;
}

export function SyncPanel({
  config,
  syncStatus,
  onRefreshStatus,
  onUpdateConfig,
  onRegenerateToken,
  onCopyPairingCode,
}: SyncPanelProps) {
  const [portInput, setPortInput] = useState(String(config.syncPort));
  const [qrSvg, setQrSvg] = useState<string | null>(null);
  const [qrVisible, setQrVisible] = useState(false);
  const [qrError, setQrError] = useState<string | null>(null);

  useEffect(() => {
    setPortInput(String(config.syncPort));
  }, [config.syncPort]);

  // Ensure content protection is released after DOM unmount commit (2 rAF + 200ms),
  // guarded by module-level monotonic ownership so remounts stay protected.
  useEffect(() => {
    return () => {
      const owner = ++globalQrProtectionOwner;
      scheduleReleaseProtectionAfterDomCommit(owner);
    };
  }, []);

  const handleToggleQr = async (nextAllow: boolean) => {
    setQrError(null);
    const owner = ++globalQrProtectionOwner;

    if (!nextAllow) {
      // Remove QR from DOM first, wait 2 rAF + 200ms, then release content protection
      setQrVisible(false);
      setQrSvg(null);
      scheduleReleaseProtectionAfterDomCommit(owner);
      await onUpdateConfig({ ...config, allowRemoteQr: false });
      return;
    }

    try {
      await onUpdateConfig({ ...config, allowRemoteQr: true });
      if (globalQrProtectionOwner !== owner) return;
      await invoke("set_window_content_protected", { protected: true });
      if (globalQrProtectionOwner !== owner) return;
      const svg = await invoke<string>("get_pairing_qr_svg");
      if (globalQrProtectionOwner !== owner) return;
      setQrSvg(svg);
      setQrVisible(true);
    } catch (err) {
      if (globalQrProtectionOwner !== owner) return;
      setQrVisible(false);
      setQrSvg(null);
      scheduleReleaseProtectionAfterDomCommit(owner);
      setQrError(String(err));
    }
  };

  const handleApplyPort = async () => {
    const parsed = Number(portInput);
    if (!Number.isInteger(parsed) || parsed < 1024 || parsed > 65535) {
      setQrError("포트 번호는 1024~65535 사이여야 합니다.");
      return;
    }
    setQrError(null);
    await onUpdateConfig({ ...config, syncPort: parsed });
    await onRefreshStatus();
  };

  return (
    <section className="card">
      <div className="card-header">
        <div>
          <h2>Tailscale 로컬 동기화 호스트</h2>
          <span className="muted-meta">
            Tailscale 사설망(100.64.0.0/10, fd7a:115c:a1e0::/48) 및 로컬호스트만
            허용 · 외부 인터넷 비노출
          </span>
        </div>
        <button
          type="button"
          className="btn-ghost btn-sm"
          onClick={() => void onRefreshStatus()}
        >
          상태 새로고침
        </button>
      </div>

      {syncStatus && (
        <div className="metrics-grid two-col-grid">
          <div className="metric-tile">
            <span className="metric-label">Tailscale 연결 상태</span>
            <span className="metric-value">
              {syncStatus.tailscale.connected ? "연결됨" : "미연결"}
            </span>
            <span className="metric-sub">{syncStatus.tailscale.detail}</span>
          </div>
          <div className="metric-tile">
            <span className="metric-label">로컬 동기화 서버</span>
            <span className="metric-value">
              {syncStatus.serverRunning
                ? `실행 중 (포트 ${syncStatus.port})`
                : "중지됨"}
            </span>
            <span className="metric-sub">
              {syncStatus.lastError ??
                (syncStatus.lastSyncedAt
                  ? `마지막 동기화: ${new Date(syncStatus.lastSyncedAt).toLocaleString("ko-KR")}`
                  : `기기 ID: ${syncStatus.deviceId.slice(0, 8)}… · 대기 중`)}
            </span>
          </div>
        </div>
      )}

      <div className="field-group">
        <label className="field-label">양방향 동기화 항목</label>
        <div className="muted-meta">
          사용량·예상 결제액 (항상 ON) · 개인 사전 (항상 ON) · 입력 기록 (PC 설정: {config.syncHistory ? "ON" : "OFF"})
        </div>
      </div>

      <div className="field-group">
        <label className="field-label">동기화 포트 (기본 18420)</label>
        <div className="key-input-row">
          <input
            type="number"
            min={1024}
            max={65535}
            className="text-input"
            value={portInput}
            onChange={(e) => setPortInput(e.target.value)}
          />
          <button
            type="button"
            className="btn-primary"
            onClick={() => void handleApplyPort()}
          >
            포트 적용
          </button>
        </div>
      </div>

      <div className="field-group">
        <label className="toggle-label">
          <input
            type="checkbox"
            checked={config.syncHistory}
            onChange={(e) =>
              void onUpdateConfig({ ...config, syncHistory: e.target.checked })
            }
          />
          <span>입력 기록 텍스트 동기화 허용 (기본 ON · OFF여도 사전·사용량 통계는 동기화됨)</span>
        </label>
      </div>

      <div className="field-group">
        <label className="field-label">
          동기화 Bearer 토큰 (Windows 자격 증명 관리자 별도 저장 · Gemini API 키와 완전 분리)
        </label>
        <div className="key-saved-row">
          <code className="masked-key">
            {syncStatus?.tokenMasked ?? "자동 생성됨"}
          </code>
          <button
            type="button"
            className="btn-danger"
            onClick={() => void onRegenerateToken()}
          >
            토큰 재발급
          </button>
        </div>
      </div>

      <div className="field-group">
        <label className="field-label">원격 데스크톱 안전 페어링</label>
        <div className="inline-actions">
          <button
            type="button"
            className="btn-primary"
            onClick={() => void onCopyPairingCode()}
          >
            수동 연결 코드 복사 (Win+V 제외 · 60초 자동 삭제)
          </button>
          <label className="toggle-label">
            <input
              type="checkbox"
              checked={qrVisible && config.allowRemoteQr}
              onChange={(e) => void handleToggleQr(e.target.checked)}
            />
            <span>QR 코드 표시 (기본 OFF · 표시 중 캡처 보호 ON)</span>
          </label>
        </div>
        <p className="hint-text">
          원격 데스크톱(RDP/RustDesk) 환경에서는 기본값인 수동 연결 코드 복사를
          권장합니다. QR 코드를 끄면 캡처 보호가 즉시 해제되어 흰 창 문제를
          방지합니다.
        </p>
      </div>

      {qrError && <div className="toast error">{qrError}</div>}

      {qrVisible && qrSvg && (
        <div className="qr-box">
          <div
            className="qr-svg-wrap"
            dangerouslySetInnerHTML={{ __html: qrSvg }}
          />
          <button
            type="button"
            className="btn-ghost btn-sm"
            onClick={() => void handleToggleQr(false)}
          >
            QR 숨기기 및 캡처 보호 해제
          </button>
        </div>
      )}

      <div className="privacy-box">
        <strong>동기화 보안 원칙</strong>
        <ul>
          <li>
            Gemini API 키와 녹음 음성 데이터는 동기화 스키마에 절대 포함되지
            않습니다.
          </li>
          <li>
            사전은 항목별 최신 수정 시각(LWW) 및 삭제 tombstone으로 양방향
            병합됩니다.
          </li>
          <li>
            사용량 이벤트는 고유 <code>eventId</code>로 중복 없이 합산되어
            PC+Android 월 예산 한도를 정확히 유지합니다.
          </li>
        </ul>
      </div>
    </section>
  );
}
