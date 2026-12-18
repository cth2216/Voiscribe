# Voiscribe Design System (`DESIGN.md`)

## 1. Brand Identity & Icon Usage
- **App Name**: `Voiscribe` (consistent across all user-facing surfaces).
- **Primary Icon**: `assets/branding/voscribe-icon.svg` (Ink `#101828` background, White `#FFFFFF` microphone capsule, Signal Mint `#35D0BA` V).
- **Strict Rules**:
  - Never redraw, distort, or add waveforms, speech bubbles, gradients, drop shadows, or decorative elements to the icon.
  - Ensure crisp legibility at `16px`, `24px`, `32px`, and larger sizes.
  - **Windows**: `voscribe-icon.ico` + PNG sizes for taskbar, Start menu, window titlebar, system tray, and in-app logo.
  - **Android**: `android-adaptive-foreground.png`, `android-adaptive-background.png`, `android-adaptive-monochrome.png` for adaptive launcher icon + in-app logo.

## 2. Color Palette (Fixed Tokens)
| Token | Hex | Usage |
|---|---|---|
| **Voiscribe Teal** | `#0E7C72` | Primary brand color, primary buttons, selected states, key accents (pairs with `#FFFFFF` text) |
| **Signal Mint** | `#35D0BA` | Icon V, voice waveform, dark mode accent (never use as large background fill) |
| **Ink** | `#0F172A` | Light mode primary text, icon background, dark mode primary background (`#1E293B` surface, `#334155` border) |
| **Cool Paper** | `#F4F6F9` | Light mode primary background (`#FFFFFF` surface, `#CBD5E1` border) |
| **Record Amber** | `#F59E0B` | **Recording state only** (never use for general buttons or brand accents) |
| **White** | `#FFFFFF` | Microphone capsule, cards, inputs, elevated light surfaces |
| **Error Red** | `#DC2626` (light) / `#F87171` (dark) | Error states only — always paired with an icon and clear text |

- **Prohibited**: Purple/blue gradients, flashy AI-app colors, glassmorphism/blur effects, decorative cards.
- **Accessibility**: WCAG AA contrast minimum (`>= 4.5:1` for body text, `>= 3:1` for large text/UI).

## 3. Typography & Motion
- **Font Stack**: `'Pretendard Variable', Pretendard, 'Segoe UI Variable', 'Segoe UI', -apple-system, BlinkMacSystemFont, sans-serif` (SIL OFL / system fallback).
- **Monospace**: `'JetBrains Mono', 'Cascadia Code', Consolas, monospace` for hotkeys and technical identifiers.
- **Motion**: Respect `prefers-reduced-motion: reduce` (disable/minimize transitions and waveform animations).

## 4. Spacing, Radius & Elevation Tokens
- **Spacing scale**: `4px`, `8px`, `12px`, `16px`, `20px`, `24px`, `32px`.
- **Border radius**: `6px` (inputs/badges), `10px` (cards/buttons), `14px` (windows/modals), `9999px` (pills/capsules).
- **Borders**: `1px solid` subtle hairlines (`#E2DFD7` light / `#1F2937` dark) instead of heavy shadows.

## 5. Screen Role Separation
- **Main Screen (Windows & Android)**: Status-only dashboard. No vertical scrolling on Windows at 100%/125%/150% scale. No start/stop recording buttons, no inline API key inputs, no expanded settings. Recording is triggered only via global hotkey (Windows) or floating button (Android).
- **Settings Screen**:
  - **Windows**: Separate Tauri window with 10 left-nav categories and scrollable right-hand content. Remembers last selected category, window size, and position.
  - **Android**: Dedicated settings list navigating to 11 independent feature screens.

## 6. 16 Common UI States
1. **First run**: Clear onboarding status, prompt to configure API key in Settings.
2. **API key missing**: Explicit warning badge + direct action to open API Connection settings.
3. **API connection success**: Verified status badge with provider/model summary.
4. **API connection failure**: Error icon + concise cause + next action.
5. **Personal dictionary empty**: Clean empty state with "Add word" / import guidance.
6. **Input history empty**: Clean empty state explaining history appears after dictation.
7. **Recording**: Signal Mint waveform + limited Record Amber indicator, elapsed/countdown timer.
8. **Transcribing**: Active progress indicator, non-blocking.
9. **Polishing**: Active progress indicator, non-blocking.
10. **Input complete**: Success toast/pill, auto-dismisses in ~2s.
11. **No speech detected**: Warning toast/pill, auto-dismisses in ~3s.
12. **Network error**: Actionable error with dismiss button, cause + retry/check guidance.
13. **Permission denied**: Clear explanation of missing mic/accessibility/overlay permission + how to grant.
14. **Microphone disconnected**: Safe fallback to system default mic + user notification.
15. **Long text in history**: Truncated preview with clean wrapping, no layout overflow.
16. **Long English model/provider names**: Ellipsis or clean wrapping without breaking card alignment.
