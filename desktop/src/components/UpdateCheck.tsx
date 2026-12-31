import { useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import type { UpdateInfo } from "../types";

export function UpdateCheck() {
  const [checking, setChecking] = useState(false);
  const [info, setInfo] = useState<UpdateInfo | null>(null);
  const [error, setError] = useState<string | null>(null);

  const run = async (action: () => Promise<void>) => {
    setError(null);
    try {
      await action();
    } catch (err) {
      setError(String(err));
    }
  };

  const handleCheck = async () => {
    setChecking(true);
    setInfo(null);
    await run(async () =>
      setInfo(await invoke<UpdateInfo>("check_app_update")),
    );
    setChecking(false);
  };

  return (
    <section className="card">
      <h3>앱 업데이트</h3>
      <p className="hint">
        버튼을 누를 때만 GitHub에서 최신 버전을 확인합니다. 자동으로 확인하지
        않습니다.
      </p>
      <div className="inline-actions">
        <button
          type="button"
          className="btn-primary"
          disabled={checking}
          onClick={() => void handleCheck()}
        >
          {checking ? "확인 중..." : "업데이트 확인"}
        </button>
        {info?.updateAvailable && (
          <button
            type="button"
            className="btn-primary"
            onClick={() =>
              void run(() =>
                invoke("open_release_page", { url: info.releaseUrl }),
              )
            }
          >
            GitHub 릴리즈에서 다운로드
          </button>
        )}
      </div>
      <p role="status">
        {info &&
          (info.updateAvailable
            ? `새 버전 v${info.latestVersion} 사용 가능`
            : `최신 버전입니다 (v${info.currentVersion})`)}
      </p>
      {error && (
        <div className="toast error" role="alert">
          {error}
        </div>
      )}
    </section>
  );
}
