# UI redesign mockups (ideas, not implemented yet)

Design explorations for the JavaFX UI, made on 2026-11-29 at Ismail's request ("too basic and default-ish").
Nothing in the app has changed yet; pick a direction first. All screens mock the **Leads** screen (UC06 + UC09/UC11
batch actions) with the real sample data from `src/main/resources/sample/leads_sample.csv`.

## How to view them

The `.dc.html` files are **Claude Design canvas** sources: they render only inside Claude's design canvas, not in a
plain browser or on GitHub.

- **To see them:** open the shared canvas link (Sufiyan shares it from the canvas's Share menu):
  https://claude.ai/artifact/Hs6gctyrzb6WQuZz4JEeZr
- **To build from them:** point your Claude at this folder - each file is a precise spec (colours, font sizes,
  spacing, radii, layout) it can translate into `app.css` + FXML.

## The directions

| File | Name | Idea |
|---|---|---|
| `Main.dc.html` | A · Ink & Emerald | Dark ink sidebar, warm-grey workspace, one emerald accent, floating batch-action bar |
| `StudioLight.dc.html` | B · Studio Light | All white, cobalt accent, pill buttons, one card per pipeline stage |
| `GraphiteNight.dc.html` | C · Graphite Night | Full dark theme, amber accent, icon rail, lead preview panel beside the table |
| `A1-TopBar.dc.html` | A1 · Top bar | A without a sidebar: deep-green top bar with text tabs, full-width content |
| `A2-QuietSidebar.dc.html` | A2 · Quiet sidebar | Sage sidebar that blends into the page, nav grouped Pipeline / Data / Admin with counts |
| `A3-SavedViews.dc.html` | A3 · Rail + saved views | Green icon rail + sage panel of saved views (To qualify, Ready for outreach, ...) and a 1-2-3 outreach workflow |

Row A1-A3 replaces A's generic sidebar and adds colour (forest green `#0F3D32`, sage `#DCE8E0`, mint `#7FD8B6`,
stage tints: slate / blue `#1F4FB8` / amber `#7A4F00` / green `#0B6B4F` / rose `#9E2A2A`). Sufiyan's current pick: **A3**.

## Building one in JavaFX

Everything used is plain JavaFX CSS: solid colours, `-fx-background-radius`, borders, `dropshadow(...)`, and a font
(Inter / Plus Jakarta Sans / IBM Plex Sans, OFL licence) bundled as a `.ttf` under `src/main/resources/com/blms/ui/`
and loaded with `@font-face` in `app.css`. No new Maven dependency (AGENTS.md §2).

- A, A1, A2, B: mostly an `app.css` rewrite plus small FXML changes (`main_shell.fxml`, `leads.fxml`).
- A3: the saved views are existing `LeadController.filterLeads(new LeadFilter(...))` calls - no backend change.
  Its 1-2-3 draft counts and "Draft" column need per-lead draft data the Leads list doesn't load today (only
  `editLead` loads drafts), so build that part simpler or discuss first.
- C: the lead preview panel is new layout in `leads.fxml` / `LeadsViewController`.

UI files are Ismail's (WORK_DIVISION.md §2); see CONFLICTS.md S-007.
