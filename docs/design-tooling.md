# Voiscribe Design Tooling & Reference Record

## 1. Reference Repositories
- **`VoltAgent/awesome-design-md`** (MIT License)
  - **Usage**: Read-only reference on GitHub (not installed locally).
  - **Extracted principles**: Clear visual hierarchy, generous whitespace, restrained color palette, explicit state tokens, and strict separation between status-at-a-glance and configuration.
  - **Rejected / Not applied**: External brand colors, fonts, layouts, copy, or logos from Linear/Vercel/Anthropic examples.

## 2. Installed Design Skills (Project-Scoped Only)
- **`nextlevelbuilder/ui-ux-pro-max-skill`** (MIT License)
  - **Scope**: Antigravity project-only (`.agent/skills/ui-ux-pro-max/`). Not installed for Kiro, Codex, or globally.
  - **Install command**: `npx --yes uipro-cli init --ai antigravity`
  - **Usage**: Initial typography and layout density exploration only. Fixed Voiscribe brand colors were never altered.
- **`pbakaus/impeccable`** (Apache-2.0 License)
  - **Scope**: Project-only for Antigravity (`.agent/`), Kiro (`.kiro/`), and Codex (`.agents/`, `.codex/`). Not installed globally.
  - **Install command**: `npx --yes impeccable install --providers=antigravity,kiro,codex --project --yes`
  - **Generated hooks**:
    - `.agents/hooks.json`
    - `.codex/hooks.json`
  - **Usage**: Self-audit workflow (`critique -> quieter/distill -> polish -> audit`) and anti-pattern detection.

## 3. Git Management
- `.agent/`, `.agents/`, `.kiro/`, and `.codex/` are excluded in `.gitignore` and never committed.
- Brand assets in `assets/branding/` and this document are committed.
