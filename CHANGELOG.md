# Changelog

All notable changes to this project will be documented in this file.

## [1.1.5]
### Upgrade
- Updates Core SDK version to 1.3.3

### Added
- `RequestTiming` and the `requestTiming` parameter: each request's response start on `requestCompleted`, besides its start, end, size and labelled bitrate
- IMA's quartiles (`adFirstQuartile`, `adMidpoint`, `adThirdQuartile`), skips (`adSkipped`) and clicks (`adClick`)
- `adSkipped` for a skip through the player and `adCanceled` for an ad left by a seek
- IMA's ad response (`adResponse`, with the number of ads when IMA knows it), and a failed IMA preroll request counts as a scheduled and requested preroll
- `playerPixelDensity()` and `adPlayheadTime()` for the core SDK

### Fixed
- An ad's start (`adPlaying`, the impression) is sent once the ad is seen moving: ExoPlayer calls an ad playing, and shows its first frame, before it plays
- An IMA ad's `adPlay` waits up to a second for IMA to describe that ad, so it carries the ad's VAST details. Only the IMA ad that is the one playing describes it
- A seek that lands in a break ends the seek at the break (`seeked`, then `adBreakStart`)
- Content resuming straight after a break sends `playing`; returning to the content's end after the postroll is not a stall or a play
- A player prepared again after an error or a stop sends `play` when it starts loading. A seek during playback carries on without `play`; after a seek made while paused it is the viewer's `play`
- A failed ad no longer sends `adEnded` or `adSkipped` after its `adError`
- Seeked can be followed by `buffering` or `pause`, and the player pausing after `ended` is not a viewer pause
- The first rendition is reported even when the playlist declares no bitrate
- The source's MIME type comes from the media item or its URL (.m3u8, .mpd), not from the segments' container
- The content playhead is held at the content duration once content ends
- Request URLs come from the request's data spec, so a retry after a connection failure is not reported with an empty URL. A cancel is named for what was loading (`PlaylistLoadAborted`, `InitSegmentLoadAborted`, `FragLoadAborted`)
- ExoPlayer's repeat of a failed ad's error as a load of its own no longer sends a second `requestFailed`
- An ad that plays out just as the content fails (the network is off) sends its `adEnded` before `adBreakEnd`
- A midroll or postroll whose ads could not be loaded is reported as one failed break (`adError` with IMA's code) once content reaches it. It was not reported at all
- An ad IMA drops because it did not start in time (error 402, after 8 seconds by default) sends `adError` with IMA's code and message. It was sent as `adSkipped`, or not at all for a postroll dropped while the end of the content was still loading
- An ad that fails to load inside its break (IMA only logs `adLoadError`, it raises no ad error) sends `adError` with IMA's code before `adBreakEnd`. Nothing reported the failure
- A failed break content stopped at (the network was off) is reported even when the viewer then seeks past the next break, or seeks back and leaves. Its failure was dropped
- A player prepared again after an error sends `play` even when the viewer seeked while it was failed. The loading time after the retry counted as paused
- Pausing while buffering sends `buffered` and `pause`, and pausing during a seek sends `pause` after its `seeked`. The pause was dropped, `playing` followed once loaded, and the paused time counted as playing
- The second and later ads of an IMA pod carry their VAST details (ad ID, creative ID, ad system) on `adPlay`. IMA describes them a few ms after ExoPlayer starts them, so they were sent without
- An IMA midroll reached by a seek carries its VAST details on `adPlay` too
- The playhead is never negative: ExoPlayer can report a content position just before 0 after a preroll
- The video duration, buffer length and video size stay the content's during an ad
- A request over `http` is reported with its own URL
- An error without a cause is reported with its own message instead of "null", and a source without a URL is left out instead of being "null"
- Releasing the SDK removes its listeners from the player

### Changed
- Release the SDK before the player and the `ImaAdsLoader`: ending the view reads the player's ad schedule
- `onAdsRequested` no longer sets the request ID to the ad tag
- A cancelled segment is reported as `FragLoadAborted` (was `FragLoadEmergencyAborted`)

## [1.1.5]
### Upgrade
- Upgrades Core SDK to 1.3.2
- Adds the ExoPlayer IMA extension (`extension-ima` 2.19.1) as a dependency
- Builds with Gradle 9.7.1, Android Gradle Plugin 9.4.1 and Kotlin 2.3.21 (JDK 17 to 25)

### Added
- **Ad tracking (Google IMA)**:
  - Forward IMA events with `onImaAdEvent` and `onImaAdError`, and call `onAdsRequested` with the ad tag
  - Ad breaks, ads and their media URLs are read from the player, so ad time is kept out of content metrics
  - New `adDataDetails` parameter for the view's ad details from your ad server or VAST
- **Playback and rendition fields**: rendition name, dynamic range (SDR, PQ, HLG), audio codec and bitrate, program date time for live streams, subtitle and audio language, picture-in-picture, fullscreen, mute, volume, playback rate and looping
- **Request fields**: CMCD data from each request (when CMCD is enabled on the player) and the CDN edge PoP from response headers
- **Error classification**: new `errorClassifier` parameter to mark a playback error as a business rule (for example geo-blocking) or a technical fault
- New `applicationDataDetails` and `viewerDataDetails` parameters for app, page and viewer context
- New `controlsEnabled` and `autoPlay` parameters for apps that draw their own controls or start playback themselves

### Changed
- Reports the software name as `fastpix-exoplayer`. Earlier versions reported `fastpix-media3`, so filter on both to see older views
- Restores the bandwidth data capture in `onLoadCanceled`, so cancelled requests report their bandwidth details again
- Sends each ad's impression once. IMA's `STARTED`, the ad's first frame and playback starting each used to send one
- Stops sending a pause after `ended` when a video plays to its end
- Reports CMCD version 1 when a request carries CMCD without a version, since ExoPlayer leaves out `v=1` as the CMCD spec allows
- Calling `release()` more than once, even from two threads at once, is now harmless. Before, a second call could end the view of another player tracked since
- Apps built against 1.1.4 keep working without recompiling: the 1.1.4 constructor is kept, hidden, beside the new one with the added optional parameters
- Compiled for Kotlin 2.1 and newer, the same as FastPix Core, so apps do not need the Kotlin 2.3 the SDK is built with
- Restructures `FastPixBaseExoPlayer` into internal components for events, media, ads and network tracking
- Adds unit tests for every component

### Removed
- **Breaking:** `FastPixBaseExoPlayer.ChunkRendition` and `FastPixBaseExoPlayer.ChunkDownloadData`. The SDK no longer uses them. Apps that referenced them must remove those references before upgrading; a library built against 1.1.4 that uses them fails with `NoClassDefFoundError`

## [1.1.4]
- Upgrades Core SDK to 1.3.1
- Removes synchronous bandwidth data capture and storage in `onLoadCanceled` to streamline event dispatching.

## [1.1.3]
- Upgrades Core SDK to 1.3.0

## [1.1.2]
Improves pulse analytics dispatch behavior during playback state transitions and updates SDK versions/documentation.

### General
- Updates `core` SDK version to `1.2.9` in `libs.versions.toml`.
- Updates `FastPixExoplayerLibraryInfo` SDK version constant to `1.1.2`.

### FastPixBaseExoPlayer
- Ensures pulse events are scheduled on `viewBegin`, `play`, and `buffering` instead of being canceled.
- Prevents unnecessary pulse cancellation on `playerReady`, `seeking`, and `buffered`.
- Updates `seeked` handling to cancel pulse events only when playback is not active, and keep pulse scheduling when playback continues.
- Stops scheduling pulse events on `variantChanged` to avoid unintended heartbeat behavior during rendition switches.

## [1.1.1]
Updates versions, refactors `FastPixBaseExoPlayer` to improve event handling, and enhances documentation.

### General
- Updates `core` SDK version to `1.2.7` in `libs.versions.toml`.
- Updates `exoplayer-data-sdk` Maven publication version to `1.1.1`.
- Configures `settings.gradle.kts` to load GitHub credentials from `local.properties`.

### FastPixBaseExoPlayer
- Refactors SDK initialization to use `FastPixAnalytics` singleton.
- Implements a coroutine-based pulse event system for periodic analytics heartbeats.
- Adds comprehensive state tracking for playback (playing, buffering, seeking, ended).
- Improves bandwidth and chunk load tracking, including better handling of canceled and failed requests.
- Ensures proper resource cleanup in `release()` by canceling background jobs and clearing state.
- Adds `FastPixExoplayerLibraryInfo` to track SDK name and version.

### Documentation
- Overhauls `README.md` with updated requirements, simplified installation steps, and clearer Kotlin integration examples.
- Adds version `1.1.1` to `CHANGELOG.md`.

## [1.1.0]

### Changed
- **Major Code Optimization and Refactoring**:
- Comprehensive code refactoring for improved maintainability and performance.
- Optimized internal components and dependencies for better efficiency.
- Enhanced code structure and organization across the SDK.
- Improved overall stability and reduced technical debt.

## [1.0.0]

### Added
- **Integration with ExoPlayer**:
  - Enabled video performance tracking using FastPix Data SDK, supporting ExoPlayer streams with user engagement metrics, playback quality monitoring, and real-time diagnostics.
  - Provides robust error management and reporting capabilities for seamless ExoPlayer video performance tracking.
  - Allows customizable behavior, including options to disable data collection, respect Do Not Track settings, and configure advanced error tracking with automatic error handling.
  - Includes support for custom metadata, enabling users to pass optional fields such as video_id, video_title, video_duration, and more.
  - Introduced event tracking for onPlayerStateChanged and onTracksChanged to handle seamless metadata updates during playback transitions.