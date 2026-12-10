# Lunavane UI design and acceptance

Design direction: a calm, precise native Android network utility. Preserve the existing Material 3 color system, system font and dynamic color; let real connection state, not ornamental surfaces, be the focal point.

- Center the empty home state and idle connection control in the available content viewport, not relative to the whole physical display. The app bar and bottom navigation have their own layout regions. Show one headline, one explanation and one primary action.
- Prefer whitespace and section headings to repeated large cards. Use compact cards for network entries and separate surfaces for runtime information. Keep settings groups flat, with dividers only between related rows.
- Shared 16dp horizontal / 12dp vertical content rhythm, maximum content width, consistent title/body/label sizes, neutral surfaces and semantic status colors. Use 48dp touch targets. Long addresses and large font scales reflow to stacked label/value rows.
- Network list and session/peer inspection are separate views. Network details open from the entry; overflow actions are anchored to their button. Moon Orbit is a dialog rather than an always-visible form. Diagnostics and traffic routing have independent tabs and scroll states. Saving a routing policy or app selection remains reachable without scrolling to the top.
- Keep existing VPN, configuration, automation, permissions and routing semantics. Do not invent status or imply a route exists before installation.

## Device acceptance checklist

Verify at 320, 360 and 411dp widths; landscape and tablet; dark/light and dynamic/static colors; default and enlarged font scale. Confirm no clipped titles, tabs, buttons, dialogs or data; center alignment of the full empty-state group, consistent card edges, and no placeholder runtime details before a session exists.

- Home: fresh install, saved but disabled, idle, connecting/cancel, authorized, failed, trusted-Wi-Fi suspension, paused, boot and permission notices.
- Networks: add, rename, delete, reorder, enable/disable, retry; details with IPv4/IPv6 and long routes; session and peer paths.
- Infrastructure: Orbit/Deorbit, offline save, Planet and Moon files, file import/export and confirmation.
- Settings: theme selection, boot dependency, trusted Wi-Fi permission and editor, routing categories, application selection and persistent save, route rules, configuration import preview/export, About and licenses.
- Diagnostics: overview, routes/conflicts, log tab, empty log, clear log.

References: [frontend-design](https://github.com/anthropics/skills/blob/main/skills/frontend-design/SKILL.md), [Android adaptive layout](https://developer.android.com/design/ui/mobile/guides/layout-and-content/adapt-layout).
