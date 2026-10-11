# Google TV polish fixes and verification

Date: 2026-10-11. Baseline: `188586fc7478740b5bab439a90d1920c1da2613f`. Final source: `44ca17029cbeced035354416d19441a0b4e4ecb1`. This combines the main polish implementation in `880a255`, the card-outline correction in `853b255`, and the final TV Addons entry-focus correction.

This follow-up implements the [physical-device polish review](google-tv-polish.md). Validation uses the same Google TV Streamer, Android 14/API 34, with its existing 1920×1080 application display override, density 320 and 60 Hz output. Raw artifacts are in `.toolchains/tv-polish-fixes-2026-10-11/`.

The final source passed 64 physical-device checks, including regressions for card-outline clipping and automatic manifest-field focus on Addons entry. Optimized performance measurements, motion inspection and the focused live Addons acceptance also use this final source. Cleanup is complete, with the optimized APK left on Home. Earlier build results are identified separately.

## Implemented outcomes

| Area | Resulting behavior |
| --- | --- |
| Catalog navigation | TV cards reserve equal two-line title slots, so Down does not prefer a taller neighboring title. Rows reserve horizontal outline clearance; TV card focus bounds include vertical clearance so the outer list keeps the scaled bottom outline visible. |
| Focus appearance | TV buttons use one rounded shape for their fill and native focus border. White focus differs from the mint selected/primary state. Phone button treatment is preserved. |
| TV details | Artwork, metadata and actions share a compact layout. New visits focus Resume, Choose a source or Choose an episode as appropriate. Returning from sources preserves the launch action. |
| Transitions | Browse sections, details and sources use restrained 160 ms entrance fades with only the active destination composed. Player composition remains outside these fades. |
| Shell navigation | Back returns to Home or its rail before exiting. Left from content returns to the selected rail item. Returning from Manage addons restores that action. |
| Search and Library | Right from the selected Search rail enters the query, scrolling it back into composition when necessary. Empty Library offers Browse Home. |
| Addons entry | TV Addons opens with Back focused, so entering the screen does not automatically focus the manifest field. Deliberately entering the field starts editing. Phone behavior is unchanged. |
| Browse presentation | The TV hero is shorter. Catalog headings identify media type, empty headings and titles have fallbacks, and action descriptions remain meaningful. |

## Regression evidence

The initial physical-device RED batch ran 14 checks: 13 failed against the old behavior and the existing source-return focus check passed. These covered catalog traversal, outlines, detail visibility and navigation. [RED results](google-tv-polish-fixes-evidence/red-instrumentation.json).

The first broader run passed 37/38 and exposed a corrected Home focus race. After narrowing an ambiguous Library CTA scroll selector, seven shell checks passed. [Initial run](google-tv-polish-fixes-evidence/green-instrumentation.json), [verified navigation](google-tv-polish-fixes-evidence/navigation-verified.json).

Host results are 369 passed, 18 skipped and zero failures: app 126 passed; core bridge 34 passed and 18 skipped; playback 209 passed. The final APK/JVM build succeeded in 2m 45s. [Build log](google-tv-polish-fixes-evidence/addon-verified-build.log).

The final debug APK passed all **64 physical-device checks in 203.234 seconds**, including TV navigation, catalog/details regressions, addon management and input, accessibility, phone layout, source setup and player layout. [Final device log](google-tv-polish-fixes-evidence/addon-verified-device.txt), [test inventory](google-tv-polish-fixes-evidence/tests.json). This supersedes the earlier 46-check batch, [50-check run on `880a255`](google-tv-polish-fixes-evidence/final-device.txt), and [51-check run on `853b255`](google-tv-polish-fixes-evidence/card-verified-device.txt). Repeated invocations are not counted as distinct coverage.

## Independent Opus 5.5 review

Claude Code's source review used the actual assistant model `claude-opus-5-5`; its completed run reported no blocking findings but identified further focus edge cases. [Model/run record](google-tv-polish-fixes-evidence/source-review-run.json), [original review](google-tv-polish-fixes-evidence/source-review/report.md).

Three findings were reproduced with targeted device regressions and corrected:

1. Late Home rows could steal rail focus after Back. Explicit rail returns now clear saved content focus.
2. Reopening a TV title could restore a deep episode. Fresh TV visits discard saved detail state; source returns and phone restoration retain it.
3. Season changes could move or hide focus. Season chips now restore focus and remain visible with their episodes.

Some initial episode tests stopped at an ambiguous scroll selector. Corrected selectors then isolated the genuine fresh-TV-entry failure while the phone and source-return controls passed. All these cases passed in the combined 46-check run. [Review RED log](google-tv-polish-fixes-evidence/review-red.txt), [corrected targeted run](google-tv-polish-fixes-evidence/review-mid.txt).

The fourth finding predicted that Down from trailing Explore catalog would return to a poster in the same shelf. The new Up/Down regression passed before any alignment change. That hypothesis remains unconfirmed; button geometry was retained rather than changed on prediction alone.

The [source follow-up](google-tv-polish-fixes-evidence/source-followup/report.md) confirmed those three fixes and identified another edge: library/progress changes after season navigation could hide the focused secondary action. Four corrected regressions reproduced failures after Save, Mark watched, progress arrival and progress clearing. Earlier attempts failed during test setup and are excluded. TV secondary actions now have restoration keys, with primary-action fallback when a control disappears; phone behavior is unchanged. All four passed in the subsequent combined batches, including the final 64-check run. [Valid RED log](google-tv-polish-fixes-evidence/secondary-actions-corrected-red.txt).

The [secondary-action source review](google-tv-polish-fixes-evidence/source-final/report.md) found no actionable defects in that fix. It reviewed the source before the later card-outline correction. Its lack of GREEN evidence reflects review timing; the completed test runs above supersede that evidence gap. [Actual model/run record](google-tv-polish-fixes-evidence/source-final-run.json).

The independent physical UI sweep ran on the `880a255` optimized APK, SHA-256 `f62c7d195ef1e9e071f284b0dccbe86a29f02860b3f98810499a047953fd86d4`. Its initial process was interrupted before its final report, with exit code 143. Opus then completed the [report](google-tv-polish-fixes-evidence/ui-review/report.md) from the retained screenshots and XML without further ADB access. The resumed report is evidence of that earlier sweep, not a new run on the final APK. [Interrupted run](google-tv-polish-fixes-evidence/ui-review-run.json), [completed report run](google-tv-polish-fixes-evidence/ui-review-summary-run.json).

That sweep reported no blocking issue or route-return failure. It confirmed the remaining bottom-outline clipping on Home cards. A targeted device test reproduced the clipping before the fix; TV card focus bounds now include vertical clearance for their scaled outline. The regression passed in both the 51-check run on `853b255` and the final 64-check run. [Outline RED](google-tv-polish-fixes-evidence/card-bottom-red.txt). A separate Opus 5.5 [source review of this correction](google-tv-polish-fixes-evidence/source-card/report.md) found no actionable defects. That reviewer did not inspect the completed GREEN log; the later device runs supply that verification. [Model/run record](google-tv-polish-fixes-evidence/source-card-run.json).

The [catalog capture from `853b255`](google-tv-polish-fixes-evidence/pre-addon-fix/performance-captures/06-catalog-end.png) also shows the complete rounded mint bottom edge, with the focus fill contained inside the card. Root inspected this capture outside the performance window.

Root and a separate read-only review checked two directional-navigation observations against the captures. Down from Explore catalog reaches the Series shelf; Up selects the horizontally aligned Michael card in Movies. Up from a full-width episode selects the central Season 2 chip while Season 4 remains the active filter. These are spatial arrow choices within a screen. Remembering the previous item for every Down/Up pair would be an additional navigation policy; neither sequence breaks the approved restoration on Back from another screen.

The UI report's `34-s2-selected` filename is misleading: Season 4 is focused and selected. Its accessibility inference also needs correction: the XML exposes the active chip as `checkable=true, checked=true`, despite `selected=false`. This is not evidence of absent selection semantics; TalkBack speech remains untested. [Season 4 selected](google-tv-polish-fixes-evidence/ui-review/34-s2-selected.xml), [Season 2 focused with Season 4 still selected](google-tv-polish-fixes-evidence/ui-review/36-s4-up.xml).

Opus then completed a separate [live UI follow-up on `853b255`](google-tv-polish-fixes-evidence/ui-followup/report.md), using the optimized APK with SHA-256 `07e47c33650515a176a70c1251f79fd4edb965eabaabf4b0d4dff38f1201776f`. It verified complete card borders at first, middle, deep-scroll and last positions, shelf navigation, repeated movie/source/Back routes, and root-section navigation. It did not inspect the motion recording or repeat the series route. [Actual model/run record](google-tv-polish-fixes-evidence/ui-followup-run.json).

That live follow-up exposed a further entry issue: choosing Addons automatically focused the manifest field and opened the keyboard. A rapid key sequence then typed four transient characters into the field. No preview or installation occurred; leaving the route discarded the draft, and no addon, configuration or library state changed. Three targeted tests failed on the previous behavior before the fix. TV Addons now initially focuses Back, while deliberate field entry and the phone path remain available. [Addon entry RED](google-tv-polish-fixes-evidence/addon-focus-red.txt). These checks and the addon-management regressions passed in the final 64-check batch.

The [Addon entry source review](google-tv-polish-fixes-evidence/source-addons/report.md) found no regression in the phone path, label editing, preview, QR or Back handling. It labeled opening the keyboard on a subsequent deliberate focus move into the field as A1 and proposed an additional Center-to-edit step. Root and the implementation review classify that as a different interaction policy: intentional field focus may open the keyboard, consistent with Search. The accepted correction prevents automatic editing merely from entering Addons. [Actual model/run record](google-tv-polish-fixes-evidence/source-addons-run.json).

The review's A2 test caveat is valid: an IME-hidden inset assertion alone can pass on a target that never displays a keyboard. The focus assertions establish the automated entry behavior; they do not independently establish keyboard opening after field entry.

The final [live Addons acceptance](google-tv-polish-fixes-evidence/addon-followup/report.md) used the installed `44ca170` optimized APK and completed with no blocking findings. Actual assistant model `claude-opus-5-5` ran for 235.11 seconds over 15 turns. [Model/run record](google-tv-polish-fixes-evidence/addon-followup-run.json).

Entry from both the rail and Settings focused Back and kept the keyboard closed, including delayed checks. One deliberate Down into the manifest field opened Gboard TV. The first Back dismissed the keyboard with the empty field still focused; the second returned to Settings with Manage addons focused. Repeated Addons visits from the rail returned to Home with its rail item focused. Screenshots and `mInputShown` checks establish this device's IME behavior separately from the instrumentation assertions. No text was entered, no addon was previewed or installed, and no provider, configuration or library state changed. This acceptance used ADB virtual-key input and Gboard TV; physical-handset and other-IME behavior remain untested.

## Performance and limits

| Exported artifact | SHA-256 |
| --- | --- |
| [Optimized TV APK](../../dist/tv-polish/kleer-tv-release.apk) | `b58aac79c2bf26fb411a282da5b33a464bc6bf04f64ec90e952ea911771c2f23` |
| [Debug APK used for instrumentation](../../dist/tv-polish/kleer-tv-debug.apk) | `023960dbc3dd454eb658361399d087364d42a11bbafd6081425434eae2d6e59c` |

[Exported artifact identities](google-tv-polish-fixes-evidence/exported-apks.json) and the [build record](google-tv-polish-fixes-evidence/build-artifacts.json) identify the final APKs and source `44ca170`. The [installed APK checksum](google-tv-polish-fixes-evidence/release-installed-sha256.txt) matches the optimized export above, and [package flags](google-tv-polish-fixes-evidence/release-package.txt) confirm it is nondebuggable.

Three cold starts measured 418, 420 and 419 ms, with a median of **419 ms**. `TotalTime` measures first Activity draw, not catalog readiness. The final optimized release produced these frame-counter samples:

| Navigation window | Frames marked janky / total | Percentage | P95 / P99 frame time |
| --- | --- | --- | --- |
| Rail focus | 12 / 697 | 1.72% | 27 / 32 ms |
| Rail focus repeat | 9 / 680 | 1.32% | 25 / 29 ms |
| Section switching | 20 / 824 | 2.43% | 20 / 77 ms |
| Catalog navigation | 16 / 609 | 2.63% | 27 / 30 ms |

[Final measurement record](google-tv-polish-fixes-evidence/performance-summary.json). The final snapshots reported [thermal status 0](google-tv-polish-fixes-evidence/release-after-thermal.txt) and [107,789 KiB PSS](google-tv-polish-fixes-evidence/release-memory.txt), about 105.3 MiB.

Earlier measurements and build identities are preserved for [`853b255`](google-tv-polish-fixes-evidence/pre-addon-fix/performance-summary.json) and [`880a255`](google-tv-polish-fixes-evidence/pre-card-fix/performance-summary.json). They do not identify the final Addons-fix APK.

These short exploratory samples support no causal comparison with earlier builds. Counters are not FPS or input latency and cannot establish long-session stability. Thermal and memory snapshots do not establish sustained thermal behavior or the presence or absence of a memory leak. Screenshots and recording occur outside measurement windows.

The [final transition recording](google-tv-polish-fixes-evidence/motion/transitions.mp4) covers Home → details → sources → details → Home → details on `44ca170`, separately from performance measurement. The 1280×720 recording contains 103 frames over 9.875333 seconds with variable frame intervals; the recorder requested 12 seconds. Root inspected all five sampled sequence sheets and observed brief entrance fades, correct return focus and no overlapping destinations in those frames. [Capture notes and sheets](google-tv-polish-fixes-evidence/motion/README.md), [video metadata](google-tv-polish-fixes-evidence/motion/video-metadata.json). Variable frame intervals and sampled sheets cannot establish app FPS, frame pacing or hitch-free motion. The previous [`853b255` recording](google-tv-polish-fixes-evidence/pre-addon-fix/motion/transitions.mp4) and [`880a255` recording](google-tv-polish-fixes-evidence/pre-card-fix/motion/transitions.mp4) remain historical evidence.

Injected ADB keys and Compose test input do not establish physical-handset text-field behavior. The earlier virtual-key text-field behavior remains qualified; no speculative IME workaround was added. Native 4K UI, HDR playback, human-heard audio, TalkBack speech and live configured-provider journeys are outside this follow-up's claims. Earlier generated-video playback evidence remains in the [original device report](google-tv-streamer.md).

Cleanup left the final optimized APK installed and nondebuggable, with Home visible and its rail item focused. The installed checksum still matches the export above. The test package and temporary device files were removed; `app.kleer` is the only remaining Kleer package, and ADB reverse mappings are empty. Existing application data, provider configuration and library state were preserved, along with the 1920×1080 display override, density 320 and animation scales of 1.0. [Final state](google-tv-polish-fixes-evidence/final-state.json), [inspected Home capture](google-tv-polish-fixes-evidence/final-state/home.png).

The retained 16-entry [process-exit history](google-tv-polish-fixes-evidence/final-state/exit-info.txt) contains force stops, instrumentation completion and package updates, with no recorded crash or ANR in that window. This bounded record does not establish long-session stability.
