import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import type { AppConfig, PairingQr, SyncStatusInfo } from "../types";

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
  onUpdateConfig: (patch: Partial<AppConfig>) => Promise<void>;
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
  const [qr, setQr] = useState<PairingQr | null>(null);
  const [qrVisible, setQrVisible] = useState(false);
  const [qrError, setQrError] = useState<string | null>(null);
  const [toggling, setToggling] = useState(false);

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

  const handleToggleMasterSync = async (enabled: boolean) => {
    setQrError(null);
    setToggling(true);
    try {
      if (!enabled && qrVisible) {
        const owner = ++globalQrProtectionOwner;
        setQrVisible(false);
        setQr(null);
        scheduleReleaseProtectionAfterDomCommit(owner);
        await onUpdateConfig({ syncEnabled: false, allowRemoteQr: false });
      } else {
        await onUpdateConfig({ syncEnabled: enabled });
      }
      await onRefreshStatus();
    } catch (err) {
      setQrError(String(err));
    } finally {
      setToggling(false);
    }
  };

  const handleToggleQr = async (nextAllow: boolean) => {
    setQrError(null);
    const owner = ++globalQrProtectionOwner;

    if (!nextAllow) {
      setQrVisible(false);
      setQr(null);
      scheduleReleaseProtectionAfterDomCommit(owner);
      await onUpdateConfig({ allowRemoteQr: false });
      return;
    }

    try {
      await onUpdateConfig({ allowRemoteQr: true });
      if (globalQrProtectionOwner !== owner) return;
      await invoke("set_window_content_protected", { protected: true });
      if (globalQrProtectionOwner !== owner) return;
      const nextQr = await invoke<PairingQr>("get_pairing_qr");
      if (globalQrProtectionOwner !== owner) return;
      setQr(nextQr);
      setQrVisible(true);
    } catch (err) {
      if (globalQrProtectionOwner !== owner) return;
      setQrVisible(false);
      setQr(null);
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
    await onUpdateConfig({ syncPort: parsed });
    await onRefreshStatus();
  };

  return (
    <div className="stack">
      <section className="card">
        <div className="card-header">
          <div>
            <h3>기기 동기화 (선택)</h3>
            <span className="muted-meta">
              PC와 스마트폰에서 입력 기록·개인 사전을 함께 쓰고 싶을 때만 켜는
              선택 기능입니다. 한 기기만 사용한다면 꺼둔 채로 완전히
              무료·오프라인 사용이 가능합니다.
            </span>
          </div>
          <label className="switch-row">
            <input
              type="checkbox"
              checked={config.syncEnabled}
              disabled={toggling}
              onChange={(e) => void handleToggleMasterSync(e.target.checked)}
            />
            <strong>{config.syncEnabled ? "켜짐" : "꺼짐"}</strong>
          </label>
        </div>

        {!config.syncEnabled && (
          <div className="info-banner">
            동기화가 꺼져 있어 로컬 동기화 포트를 열지 않으며 Tailscale도
            필요하지 않습니다.
          </div>
        )}
      </section>

      {qrError && <div className="toast error">{qrError}</div>}

      {config.syncEnabled && (
        <section className="card">
          <div className="card-header">
            <div>
              <h3>Tailscale 로컬 동기화 호스트</h3>
              <span className="muted-meta">
                Tailscale 사설망(100.64.0.0/10, fd7a:115c:a1e0::/48) 및
                로컬호스트만 허용 · 외부 인터넷 비노출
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
              사용량·예상 결제액 (항상 ON) · 개인 사전 (항상 ON) · 입력 기록 (PC
              설정: {config.syncHistory ? "ON" : "OFF"})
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
                  void onUpdateConfig({ syncHistory: e.target.checked })
                }
              />
              <span>
                입력 기록 텍스트 동기화 허용 (기본 ON · OFF여도 사전·사용량
                통계는 동기화됨)
              </span>
            </label>
          </div>

          <div className="field-group">
            <label className="field-label">
              동기화 Bearer 토큰 (Windows 자격 증명 관리자 별도 저장 · API 키와
              완전 분리)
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
              원격 데스크톱(RDP/RustDesk) 환경에서는 기본값인 수동 연결 코드
              복사를 권장합니다. QR 코드를 끄면 캡처 보호가 즉시 해제되어 흰 창
              문제를 방지합니다.
            </p>
          </div>

          {qrVisible && qr && (
            <div className="qr-box">
              {/* The 4-module margin is the quiet zone scanners need. */}
              <svg
                role="img"
                aria-label="페어링 QR 코드"
                width={240}
                height={240}
                viewBox={`-4 -4 ${qr.size + 8} ${qr.size + 8}`}
                shapeRendering="crispEdges"
              >
                <path d={qr.path} fill="#0f1219" />
              </svg>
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
                모든 API 키와 녹음 음성 데이터는 동기화 스키마에 절대 포함되지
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
      )}
    </div>
  );
}
