# Location privacy and VPN behavior

Ciel never infers a user's physical location from a network address by
default. This matters when a VPN such as Proton is enabled: an IP lookup sees
the VPN exit node, not the user's home or current position.

The non-secret settings live in the per-user profile (or the public template
`ciel_settings.properties`):

| Setting | Default | Meaning |
| --- | --- | --- |
| `ciel.location.mode` | `configured` | Use only `astronomy.properties`'s explicit ZIP/coordinates. Other values are `physical` (Windows location provider), `network` (IP geolocation), or `none` (disable location-dependent weather/astronomy). |
| `ciel.location.speakArea` | `false` | Do not say the city/area in normal weather or alert speech unless enabled. |
| `ciel.location.shareCoordinates` | `false` | Do not put coordinates, city, or timezone in the cross-device location snapshot unless enabled. |
| `ciel.location.allowVpnEgress` | `false` | Required in addition to `mode=network`; prevents an accidental VPN-based location lookup. |

For a user who wants physical weather/astronomy while using a VPN, choose
`mode=physical`. For a fixed home observatory, leave the default and set an
explicit ZIP or latitude/longitude locally. Choose `mode=none` when no
location-dependent feature should run or speak. An unavailable location is
handled as a clean, silent capability result rather than coordinates `0,0`.

The shared `.local/current-location.json` records the policy and provider
state, but omits exact coordinates and area names by default. These values are
only included when coordinate sharing is explicitly enabled.
