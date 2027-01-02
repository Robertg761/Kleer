# Kleer on phones and Google TV

## What to try

| Area | How to use it |
| --- | --- |
| Posters | Hold a Home or search poster for title actions. Play appears when the video is known. For a series without a known episode, open Details to choose one. |
| Home | Open Settings → Home rows. The arrows move a row. Its controls let you name it, restore its name or move it to the first catalog position. Continue watching stays above the catalog. |
| Recently viewed | Opening details adds a title to a list of up to 12 in the current session. Switching profiles clears the list. Kids profiles do not display it. |
| Continue watching | The newest progress appears first. Turn on Tidy Continue watching to hide entries older than 90 days. Unknown dates remain visible. The existing Upcoming episodes feature surfaces new releases for followed series. |
| Search | If providers return no titles, Kleer looks for close spellings in up to 350 loaded catalog items, including alternate names when provided. |
| Spoilers | Turn on Hide spoilers in Viewing and controls to conceal unwatched episode images and descriptions. Choose Hide watched on a series to filter its episodes. Show all restores them. |
| TV navigation | Hold an arrow to move faster along a shelf. Loop poster rows wraps to the first card after the last item, including See all. Adjust Screen margins and the Hold OK action in Viewing and controls. |
| TV Menu button | Press Menu on a Continue watching card or Library poster for that title’s actions. On the sidebar, Menu opens Quick settings. During playback it opens playback settings. |
| Quick settings | Select Settings again while there to open the compact menu. On phones this also puts profiles, downloads and addons within reach. |
| Real-Debrid on TV | With a key configured, move right along the Library filters to Real-Debrid. You can also open it when the Library is empty. Back from playback returns to the selected file. |
| Chapters | On a phone in compact landscape, open More → Chapters. Chapter jumps become available when the video has chapters and supports seeking. On TV, OK still pauses during an intro if seeking is unavailable. |
| Playback | Hold the picture on a phone for temporary 2× speed when supported. Release to return to the chosen rate. Swipe controls adjust window brightness on the left and media volume on the right. Vibrations and exit confirmation are optional. |
| Audio and subtitles | Timing corrections are remembered per profile and catalog video. Reset timing clears the correction. Language choices and playback defaults stay on the device. |
| Subtitles after skipping back | Turn it on under Audio & subtitles in Settings → Playback or in the player. Leave subtitles Off and skip back up to a minute. Subtitles appear briefly and disappear once playback catches up. Use Subtitle timing in the player to adjust the text while keeping subtitles Off. |
| Loudness equalization | Turn it on in Settings → Playback or in the player’s Audio & subtitles menu. It softens loud scenes and lifts quiet dialogue. Surround sound plays in stereo. The player explains when audio passthrough prevents equalization. |
| Picture in picture | Disable automatic entry to keep manual entry only. Availability depends on Android and system settings. |
| Phone shortcuts | Hold the Android launcher icon for Continue watching or Downloads on launchers supporting dynamic shortcuts. |
| Downloads | Pick Automatic or a resolution ceiling. Unknown resolutions are excluded when a ceiling is set. Mobile data stays off by default. Android queues Wi-Fi downloads until a suitable connection is available. |
| Optional download actions | Queue one following episode when manually downloading an episode. It must be available and unwatched. Delete finished downloads removes the offline file when playback reaches the end. Both are off by default. |
| Playback remote | Pair a phone and TV on the same local network. Open Your TV to pause, resume, jump 10 seconds, restart or toggle captions. Select an editable TV text field and use Type in selected TV field. Passwords, codes and links remain local. |
| Phone to TV | Choose Continue on the paired TV in playback settings, or enable Offer paused videos for a chosen TV. Both apps must be open. The TV offers Resume, Start over and Dismiss. |
| TV to phone | Enable Phone handoff in the TV profile's Phones settings. On the paired phone choose Continue on phone. The TV pauses and the phone resolves its own source for that catalog video. |
| Progress | Pausing requests account sync after the progress report. Device hints identify local viewing or an explicit send where the position matches. Account history alone does not identify the originating device. |

## Device checks before publishing

1. Run the Android build and instrumented tests. Check an Android phone in portrait and landscape, then Google TV using a physical remote.
2. Exercise hold, release, system interruptions, screen lock, backgrounding and a source change while held. Check that playback speed and window brightness return to their original values.
3. Open a long series on TV. Mark an episode watched, filter a fully watched season, restore it, change seasons, and check Back restores the original card.
4. Pair two devices. Try both handoff directions, decline an offer, change profiles, disconnect Wi-Fi and retry. Confirm a paused TV does not accept a replacement video and a kids profile cannot transfer prohibited titles.
5. Check quality ceilings against mixed and unknown resolutions. Confirm Wi-Fi waiting, no duplicate files and retention of unfinished downloads. Test optional deletion only with a disposable download.
6. Repeat navigation with large text and reduced motion, and test automatic picture in picture both enabled and disabled.
7. At a fixed TV volume, compare the same conversation, loud scene and return to dialogue with Loudness equalization off and on. Try stereo and 5.1 audio. Check for sudden peaks, audible volume swings between words and changes to lip sync. Confirm that both menus show the same choice after reopening Kleer.
