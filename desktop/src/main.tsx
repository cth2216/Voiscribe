import React from "react";
import ReactDOM from "react-dom/client";
import App from "./App";
import SettingsApp from "./SettingsApp";
import "./styles.css";

class SettingsErrorBoundary extends React.Component<
  { children: React.ReactNode },
  { error: Error | null }
> {
  constructor(props: { children: React.ReactNode }) {
    super(props);
    this.state = { error: null };
  }

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  render() {
    if (this.state.error) {
      return (
        <div style={{ padding: "24px", fontFamily: "sans-serif", color: "#0F172A" }}>
          <h2 style={{ margin: "0 0 8px" }}>설정 화면을 불러오지 못했습니다</h2>
          <p style={{ margin: "0 0 12px", color: "#475569" }}>
            {this.state.error.message}
          </p>
          <pre
            style={{
              padding: "12px",
              background: "#F1F5F9",
              borderRadius: "8px",
              overflow: "auto",
              fontSize: "12px",
            }}
          >
            {this.state.error.stack}
          </pre>
        </div>
      );
    }
    return this.props.children;
  }
}

const params = new URLSearchParams(window.location.search);
const isSettings = params.get("window") === "settings";

ReactDOM.createRoot(document.getElementById("root") as HTMLElement).render(
  <React.StrictMode>
    {isSettings ? (
      <SettingsErrorBoundary>
        <SettingsApp />
      </SettingsErrorBoundary>
    ) : (
      <App />
    )}
  </React.StrictMode>,
);
