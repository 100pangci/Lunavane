# Lunavane UI design and acceptance

Design direction: a calm, precise native Android network utility. Preserve the existing Material 3 color system, system font and dynamic color; let real connection state, not ornamental surfaces, be the focal point.

- Center the empty home state and idle connection control in the available content viewport. Show one headline, one explanation and one primary action. The crescent and orbit illustration belongs to setup. Reserve the animated ring for busy connection states and respect reduced motion.
- Reserve 80dp for the scrollable leading rail and at least 600dp for content. Center the rail destinations vertically and allow scrolling on short screens. Align the title and network add action to the list edges. Cap tab underlines at 96dp. Use bottom navigation below 680dp of available width. Keep the same four destinations and hide both controls inside Settings. Verify that resizing preserves the selected destination and scroll position.
- Keep network and World IDs in monospace. Allow selection of installed addresses and World IDs. Give diagnostic messages the full line below their timestamps.
- Prefer whitespace and section headings to repeated large cards. Use compact cards for network entries and separate surfaces for runtime information. Keep the settings overview flat and spacious, with no row-by-row dividers. Group network/connection and app preferences; show current values and open the detailed appearance, boot, automation, routing, configuration and About pages on demand.
- Shared 16dp horizontal / 12dp vertical content rhythm on operational screens. Settings uses its own 24dp preference inset, 72–84dp minimum row heights, 16dp vertical padding, 28dp group gaps, and 20dp editor spacing. Keep maximum content width, consistent title/body/label sizes, neutral surfaces and semantic status colors. Use 48dp touch targets. Long addresses and large font scales reflow to stacked label/value rows.
- Network list and session/peer inspection are separate views. Network details open from the entry; overflow actions are anchored to their button. Moon Orbit is a dialog rather than an always-visible form. Diagnostics and traffic routing have independent tabs and scroll states. Saving a routing policy or app selection remains reachable without scrolling to the top.
- Keep existing VPN, configuration, automation, permissions and routing semantics. Do not invent status or imply a route exists before installation.

## Connection and navigation details

- When exactly one network is enabled, show its saved name or monospace ID above the enabled count. Keep the count and a generic title for multiple targets. The row opens Networks. Only the power control starts a connection.
- Keep the network summary, notices and connection details in one column with matching edges. During a session, use two independently scrollable panes when the content area is wider than it is tall and at least 760dp wide. Keep power and connection status on the left. Check one and multiple networks, including pending authorization. Show aggregate counts for multiple targets only.
- Use a static dot on the idle power ring and a moving arc during progress when motion is enabled. Use tonal navigation indicators and an underline for tabs. Keep tab heights equal when a label wraps.
- Place the Orbit action alongside the Moon empty state. In Diagnostics, omit unavailable recovery, underlay, MTU and identifier rows and show rebuilding only while it is in progress.
- At 320dp with 130% font scale, check that an unnamed network’s 16-digit ID fits on the home row and that the full row opens the saved list.

## Device acceptance checklist

Verify at 320, 360 and 411dp widths; landscape and tablet; dark/light and dynamic/static colors; default and enlarged font scale. Confirm no clipped titles, tabs, buttons, dialogs or data; center alignment of the full empty-state group, consistent card edges, and no placeholder runtime details before a session exists.

- Home: fresh install, saved but disabled, idle, connecting/cancel, authorized, failed, trusted-Wi-Fi suspension, paused, boot and permission notices.
- Networks: add, rename, delete, reorder, enable/disable, retry; details with IPv4/IPv6 and long routes; session and peer paths.
- Infrastructure: Orbit/Deorbit, offline save, Planet and Moon files, file import/export and confirmation.
- Settings: verify spacious preference rows and collapsing large title; navigate into each group and back; theme selection, boot dependency, trusted Wi-Fi permission and editor, routing categories, application selection and persistent save, route rules, configuration import preview/export, About and licenses. Check that long BSSID lists and controller route decisions are collapsed by default and expand independently.
- In Settings, verify that Back returns from Trusted Wi-Fi to Automation, from route rules to traffic routing and from licenses to About. Each parent then returns to the settings overview. See [SettingsNavigationTest](../app/src/test/java/nova/lunavane/ui/SettingsNavigationTest.kt).
- In the configuration preview, start with a file containing trusted Wi-Fi rules. Check that selecting overwrite enables the three import choices and switching back to merge preserves the checkboxes. Verify that applying rules keeps the local feature switch unchanged.
- Diagnostics: overview, routes/conflicts, log tab, empty log, clear log.

References: [AOSP settings guidelines](https://source.android.com/docs/core/settings/settings-guidelines), [frontend-design](https://github.com/anthropics/skills/blob/main/skills/frontend-design/SKILL.md), [Android adaptive layout](https://developer.android.com/design/ui/mobile/guides/layout-and-content/adapt-layout).
