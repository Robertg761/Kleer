# The source Play chooses: the viewer's language, and the one played last

Date: 2026-11-18. Source at the start: `95faefa`. Two reports from the living room TV:

1. An American series (Shameless) started from a release made for Japan: English sound, with subtitles nobody asked for.
2. After the app sat idle for a long time, Continue playing opened the source list instead of carrying on with the source it had been using.

Both are worked out and checked on the JVM only. Nothing here has been run on a television yet; what to look at there is in the last section.

## 1. Releases made for another market

Play took the best-ranked source: what starts at once first, then resolution and picture quality. The language a release says it carries played no part, so a 4K release tagged Japanese outranked a 1080p one in English.

What changed:

- **A release's languages are read** (`SourceLanguages.kt`, `parseReleaseLanguages`): the flags Torrentio and Comet print, language words behind the title part of a release name ("Show.S01E02.1080p.JAPANESE"; "The French Dispatch" is not French), lines an addon writes about languages, and the script a release name is written in. "MULTi" and "Dual Audio" mark a release that carries several.
- **A release is "made for another market"** (`foreignRelease`) when it names its languages, none of them is the viewer's or the title's own, and it does not claim several. The viewer's languages are the audio language chosen in Kleer and the device's language (`ViewerLanguages`); the title's own come from the countries its catalog lists and from what most sources on offer declare, so a Korean film's "KOREAN" releases are the film itself. A release that says nothing is the title as it was made. When the viewer's language is not known, nothing is judged.
- **Such a release ranks behind the others that are as quick to start** (`sourceScore`, 55 points: more than any difference in resolution, less than a different tier). It still plays when it is all there is, and it never drops below something that has to be downloaded first. The source list shows its language as a badge.
- **The next episode does not stay on it** when a release in the viewer's language is ready (`bestSource`), and neither does Continue playing (`rememberedSource`). A stream that failed is replaced by one in the viewer's language first (`alternativeSource`).
- **A subtitle shown only because the file marks it as default is dropped when the viewer cannot read it** (`readableSubtitleInstead`, applied by `Media3Engine.avoidUnreadableSubtitle`): with subtitles on, Media3 falls back to the default-flagged track when nothing matches the chosen language. A default track in a language the viewer reads takes its place if the file has one; otherwise none is shown. A track the viewer picked is never touched, and signs-and-songs for the spoken language stay. Subtitles that are part of the picture cannot be turned off; only the ranking avoids those.

## 2. Continue playing after a long idle

Continue playing asks every provider for its sources again and starts the best one. It opened the source list whenever that produced nothing to start: the providers did not answer in the 15 seconds Play has (the first request after a night idle is the slow one), the refresh was refused, or the provider no longer marked the release as cached.

The core already records the stream each video was last played from (`ctx.streams`, encrypted with the rest of its storage), so nothing new is stored. The snapshot's `rememberedStreams` is now projected (`CoreSnapshot.rememberedStreams`), and `QuickPlayController.prepare` uses it:

- **Listed again: started at once**, from the fresh listing, without waiting for slower providers. It is matched by addon and file (`sameRelease`: info hash, or file name with the release group and size), not by link, so the link is the one made now.
- **Providers silent after 6 seconds, refresh refused, or time up: the saved copy is started.** A debrid addon's link is a resolver address that makes a new link when it is opened, so a saved one still plays. This applies to saved links only; a saved torrent is only ever matched to a fresh listing.
- **Listed but no longer marked ready, and nothing else is: it is started anyway**, as the best guess.
- **Not used** when its addon is gone or off, when the device cannot decode it, when it is far too small for the title, or when it was made for another market and a release in the viewer's language is ready.

If the saved source then fails to play, the player's own recovery takes over as before: the same source again, then another one, then the message with the source list.

## Tests

- `SourceLanguagesTest`: reading languages, the ranking (and that it is unchanged when the viewer is unknown or the title is foreign itself), binge continuity, the replacement order, `sameRelease`.
- `QuickPlayControllerTest`: the nine cases above for the saved source.
- `PlaybackClassificationTest`: `readableSubtitleInstead`.
- `CoreProjectorTest` and, against the real core, `CoreNativeIntegrationTest`: the record reaches the app with its addon and link.

All unit tests pass (app 298, playback 562, core-bridge 77 with the host core); the instrumented tests and the desktop app compile.

## Still to see on a television

- Shameless: Play picks an English release, and the Japanese one carries a "Japanese" badge in the source list.
- A file with a default subtitle track in another language starts without subtitles when the subtitle setting is "Automatic" or a language the file lacks.
- After a night idle, Continue playing goes straight to the video.
