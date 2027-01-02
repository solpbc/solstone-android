# Changelog

All notable changes to the solstone app on android are recorded here. The format
follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); this project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Fixed

- one photo your journal couldn't take could hold up the rest of a folder. the other photos can now go through.
- status said "all caught up" and "everything is in your journal" on a newly connected journal before anything from your phone had gone into it. it now says "connected" and "nothing waiting to sync" until something goes in. if you were already connected, you may see this until the next thing goes in.
- status no longer says "all caught up" while notes, screenshots, glows or folder changes on your phone can't go in yet, such as when a folder is paused or your journal needs an update. it says "connected".
- status no longer says "everything is in your journal" while your phone still keeps an audio or screen recording it couldn't finish.
- when the glow guide showed that microphone or camera access was off, its pictures could still show a lit microphone or an opening camera, and it still mentioned dragging the camera preview. those pictures now show the microphone muted or the camera closed, the camera-preview note stays hidden while camera access is off, and glow settings updates when you come back from android settings.
- status no longer says "all caught up" or "everything is in your journal" while your phone holds a Garmin watch audio clip it couldn't finish or an item your journal couldn't take, or while a source is waiting for you to finish setting it up again. it says "connected" or "nothing waiting to sync" instead.
- when the solstone app on android is in a language that has a translated privacy policy on solpbc.org, the privacy links in settings and about now open that language's page directly instead of following your browser's language, and the notice saying the policy is in English no longer appears.
- in Telugu, labels and instructions across import, screenshots, folders, calendar, settings, notifications, and connection status now read more clearly.

## [2.1.88] - 2027-01-01

### Fixed

- if you moved to a new phone, or reinstalled the solstone app, while your Garmin watch still had audio to send, some of it could be lost. now the app starts from the oldest audio your watch still has. and if only the end of a clip was still on your watch, that end now goes to your journal.
- in your journal, some changes failed every time in the solstone app on android, including sharing or unsharing an experience, naming who said a line in the memories view or an activity, moving or removing an activity's picture, separating grouped workout records, and undoing an edit you made to an activity. now they work.
- if you'd said no when a glow asked for your microphone or camera, the glow guide could still say your microphone was on in voice mode or show cameras as on. now the guide says that access is off.

## [2.1.87] - 2026-12-31

### Fixed

- when you open a source or an import from "add more", going back now takes you to the same place in your search results.
- before you've connected a journal, the folders and screenshots pages now say "needs a journal" instead of "ready to set up".
- with large text, tapping "show me where" could open the instructions below the screen. now they scroll into view.
- when you switched off one of your calendars, events still waiting on your phone could go to your journal. now, switching one off keeps them out. what's already in your journal stays there.
- after you paired with a new journal, an unfinished calendar import could continue before you confirmed the new event count. now it waits until you do, then carries on. events already queued can still go to the new journal.

## [2.1.86] - 2026-12-30

### Added

- the solstone app on android now comes in Vietnamese.
- the solstone app on android now comes in Marathi.

### Changed

- the solstone app on android does less work while it's open.
- the solstone app writes less to phone storage when a check on a chosen folder finds nothing new. it also checks folders with many subfolders faster, and finishes faster when you set up a large folder, bring in older files, or delete many files from one.
- checks on your screenshots folder finish faster when it's large: the solstone app skips re-reading unchanged screenshots that are too big, couldn't be read, or fall outside what you chose to bring in.
- receiving audio from a Garmin watch reads and writes less to phone storage as each clip comes in.

### Fixed

- changing the app's language could close your journal. the page you were reading now stays open.
- if your phone lost its connection to your journal, you sometimes had to close a tile and open it again. now an open tile reconnects the next time it needs your journal.
- the glow guide showed the wrong half to tap for the rear camera. when you start with the front camera and split the view, the guide now shows a tap on the bottom half.
- in Thai, the words for "your journal" now appear in the right order before you pair your phone.
- in Burmese, counts, dates, file sizes, and other numbers in the app could show Myanmar digits instead of the 0-9 digits used in the surrounding text. they now use 0-9 digits.
- in tile names and page titles, some letters in Vietnamese names and words, like the "Đ" in "Đặng", could show in a different typeface from the rest of the word. now the whole word matches.
- on some phones, saving a file from a page in your journal always failed. it now saves. if a save fails, the app removes the unfinished file it made. it doesn't remove a file that already had something in it, or one that changed after the app made it.
- on some phones, a file you brought in through a page in your journal could disappear from that page once it arrived. the page now shows that it's in your journal.
- if you'd changed an unfinished journal export file, continuing or canceling the export could add to it or delete it. the app now checks that the file holds only what the app saved. if it holds anything else, or the app can't tell, the app leaves the file alone.
- pausing a journal export could leave it looking like it was still saving, with no resume button. it now stays paused until you resume or cancel it.
- if the app restarted while a journal export was paused, resuming could fail and delete the unfinished file. now resuming continues the unfinished file.
- if you'd paired with another journal while a journal export was paused and the app restarted, resuming could ask that journal for the export. now the export ends, and that journal isn't asked for it.
- notifications from your journal could stay on screen after you turned them off or unpaired your phone, if the app couldn't write to phone storage. they now clear, including after the app restarts.
- with large text, the status at the top of a page could be cut off. now it gets smaller to fit.
- with large text, settings in some languages could lose a row's arrow and split the version number or a long word across lines. now the arrow stays, and numbers and words stay in one piece.
- in some languages, the "show me where" picture could cut off its "pair a device" button, mostly with slightly larger text. now the whole button shows.

## [2.1.85] - 2026-12-29

### Changed

- if the app can't read your saved switches on this device, all sources now stay off instead of running. home, status and the widget show that your switches couldn't be read, while the audio Quick Settings tile and notification show "needs attention". you can view the error details, start with switches off, or try reading them again if the file isn't damaged.
- folders you add or already have now leave out software packages (toolkits, code libraries and build output) by default. the setup preview and folder page list what's left out, with a switch to bring them in. files from them that are already in your journal stay there.
- home, status and the home-screen widget no longer show the "there's a gap in your journal" or "an unfinished item couldn't be checked" notices. technical details still includes that history.

### Fixed

- if an audio recording couldn't be finished as it was being saved, the app could delete it. now it keeps the recording and tries again the next time the app starts.
- if you'd stopped intake, and turning audio on from the home-screen widget or Quick Settings tile couldn't save your choice, intake could start running again. now intake stays stopped.
- if turning audio off couldn't save your choice, the notification didn't always show "needs attention". now it matches home and the widget.
- when you copied an old file into a folder you'd already turned on, it could show up years back in your journal.
- if you'd stopped intake and then tapped "start intake" on the notification, the app could add to your journal while home and the widget still said it was paused. now they match.
- if the app didn't have permission to use your microphone, location or camera, tapping "start intake" on the notification, or the widget's audio switch, could close the app. now it stays open.
- if you'd stopped intake and turned on a source that still needed a permission, your other sources could start again before you'd answered. now the app waits for your answer, and intake stays stopped if you say no.
- the widget's audio switch could start audio when it was already on, or turn it off when intake was stopped. now it stops audio that's on, and starts intake again if you'd stopped it.
- if the app wasn't allowed to use your microphone, tapping the widget's audio switch could start your other sources again after you'd stopped intake. now it opens audio's page in the app instead.
- after you turned audio on or off, the widget could still show audio as off when it was on, or on when it was off. now the widget changes with audio.
- turning off audio could also pause Obsidian and your folders. now they keep going.
- one recording from your watch or one set of changes from Obsidian that your journal wouldn't take, or one damaged glow, could hold back the later ones of the same kind. now the later ones go to your journal.
- a big import could hold up everything else until it finished, and sometimes an import waited without ever starting. now both go ahead.
- if you still had to confirm your journal's mark, or pairing stopped partway, the app could say your journal was offline. now status says what's left to do, with a button to do it.
- on android 11 and older, a calendar with a lot of events could stop coming into your journal. now it keeps coming in.
- in Hindi and Burmese, when something answered instead of your journal and didn't show a mark, the label under "what answered" could read awkwardly. it now reads naturally.
- with large text, the question marks that show when your journal's mark isn't available could be cut off. now they fit.
- when a button's label took two lines, the second line started at the left. now both are centered.

## [2.1.84] - 2026-12-28

### Changed

- screenshots still waiting to go to your journal from a folder you've switched away from now stay on your device until you choose that folder again.
- on a phone or a closed foldable, once your journal is updated, the back gesture or button undoes the links you followed in your journal, one at a time, and then goes home. if a dialog or a photo is open over the page, back closes only that. once you switch views from the bottom bar, back goes straight home. on a tablet or an open foldable, back undoes links and closes dialogs the same way.

### Fixed

- privacy fix, please update. if you let glow use your microphone or camera, the app could later start adding audio, or a photo from your rear camera every minute, to your journal in the background, even though you'd never turned audio or camera on. now what you allow for glow doesn't turn on anything else. if this already happened to you, updating won't turn them off: check audio and camera on home, and turn off any you don't want.
- if you edited a screenshot in your currently selected folder while it was waiting to go to your journal, the original could still turn up there. the app now checks the file again first.
- glow settings now tells you when your phone can't confirm a deletion.
- with "choose photos with your journal" on for a folder, one photo your phone couldn't read could keep new photos from showing up.
- when you change the text size on your device, the same view of your journal stays open with your edits intact.
- on some tablets and open foldables, your journal's bottom bar could sit under the gesture bar. now it stays above it.

## [2.1.83] - 2026-12-27

### Added

- the solstone app on android now comes in Japanese, Korean and Indonesian.

### Changed

- on a phone or a closed foldable, your journal now opens full screen. tap your journal's mark at the bottom of home, or swipe up from it. to go back home, tap the X, or pull down on the top bar, or on the page when it's scrolled to the top.
- on a tablet or an open foldable, your journal now stays open beside home where there's room, and you can hide home to give it the whole window. status, settings and your sources open over your journal, and on android 15 and newer, so do tiles you've pinned on home. closing any of them brings you back to where you were.
- your journal keeps your place when you fold or turn your device, or resize the window.
- turn your phone on its side and home now takes the whole screen, with status one tap away.

### Fixed

- if you turned screenshots off or paused them while some were going into your journal, the ones still waiting could go in too. now those wait on your device until you turn screenshots back on or resume.
- if the app couldn't save your choice when you turned off a folder, your screenshots or Obsidian, what you turned off could come back on the next time the app started. now the app tells you it couldn't save, and keeps trying while it's open.
- if you turned off a folder or your screenshots while the app was still checking them, and the app closed before it finished, they could be on again the next time it started. now the app saves your choice without waiting for the whole check to finish.
- if the app couldn't read its list of your folders when it started, it could start with an empty list, and you'd have to add your folders again. now your folders come back once the app can read the list. if the list is damaged, you still have to add them again.
- with "choose photos with your journal" on for a folder, a photo could still go into your journal whole if it was already being prepared when you turned that on. now only its details go, unless your journal asks for the photo.
- if part of a folder couldn't be read when you turned on "choose photos with your journal", older photos there could later come into your journal as if they were new. from now on, when you turn it on, your journal doesn't choose from them until you tap "scan older photos".
- when you set up a folder with the "start from today" button, files from before today could still come in. now only files from today on come in.
- if the solstone app could no longer read a folder and you chose a different one in its place, your journal could mix up the files in the two. now the one you choose is added as its own folder, with its own setup.
- losing your connection while your journal is open no longer closes the journal or loses what you were typing. the app reconnects automatically when your journal is reachable again.
- when you undid an edit to a note in a folder you've added, put back an older copy, put back a note you had deleted, or edited a note around the time you renamed it, your journal could miss the change. it now gets the text that's in the file. if any of these already happened to a note, your next edit to it brings your journal up to date.
- in a folder you've added, if you edited a picture before it had gone into your journal, or cut a long note short, that file could get stuck waiting and hold up other changes from your folders. now they go into your journal as usual.
- if you also added your Obsidian vault under folders, switching vaults no longer cuts off access to that folder.
- tapping a journal notification while another journal page is still loading no longer loses the option to try again if the notification page fails to load.
- if you lose the connection after choosing to keep both devices or replace one, the app now keeps your choice while it checks what happened.

## [2.1.82] - 2026-12-26

### Changed

- once your journal is on 2.0.120 or later, you can usually pick up where you left off when you reopen the dashboard, including what you were typing.

### Fixed

- security fix. if the connection ended with the dashboard open, another app on your phone could receive a pending dashboard request. the old address couldn't give it access to your journal. your journal can't tell if this happened.
- on a small phone or with large text, buttons and labels now move to a new line instead of breaking inside a word or being cut off.
- in Thai, Burmese and Chinese, the description on a source's tile now keeps the size you chose. before, it could shrink to about half that size.

## [2.1.81] - 2026-12-24

### Added

- the solstone app on android now comes in Brazilian Portuguese.

### Changed

- in Spanish, French, German and Italian, wording across the solstone app on android is corrected and reads more naturally.

### Fixed

- in other languages, the date your watch last checked in is now written in your language's order.
- in other languages, lines that count folders, notes and screenshots now read right when there is only one, and alert settings that mention your phone or tablet now read correctly.
- with a single note to bring in, progress now says "0 of 1 note" instead of "0 of 1 notes".

## [2.1.80] - 2026-12-22

### Changed

- the solstone app on android now does much less work while open, updating the screen only when something on it changes.
- the solstone app no longer wakes your connected wear os watch for glow changes that only affect your phone, and does less work when audio from your watch goes into your journal.
- the glow scene you pick on your phone is now the one your wear os watch uses too, once solstone on the watch is updated.

## [2.1.79] - 2026-12-21

### Changed

- the app icon has a redrawn sun, and a version that follows your wallpaper colors if you use themed icons.

### Fixed

- when your journal refuses a glow, home and glow settings now say so, and glow settings let you remove it from your phone.
- if your journal is too old to take glows from your watch, status now says your journal needs an update instead of showing them as waiting to sync.
- opening solstone in dark mode no longer starts with a cream screen.
- in other languages, the import row under "so far" in status now uses your phone's language instead of English "import".
- when your phone has a connection and can't reach your journal, status now suggests checking that your journal is running and not blocked by a firewall before pairing again. if you connect directly, it also asks you to check that your journal is on the same network as your phone.

## [2.1.78] - 2026-12-21

### Added

- glows you leave on your wear os watch now reach your journal through your phone, when your journal supports them.

### Changed

- on the "your journal" screen, the line under "i already have a journal" now says "paste a pairing link or scan a code" to match the "connect your journal" screen it opens.
- before you connect a journal, the top status button now reads "on this device" and sources appear first on home on phones.
- "create your journal" now asks which computer first (mac, windows, or linux), then offers "send yourself the link" or "open the setup page".
- "show me where" now opens right on the connect screen instead of in a separate popup.

### Fixed

- the scan screen now matches the connect screen's instructions, and pressing back on the scan screen now returns to connect instead of leaving pairing.
- the Obsidian screen no longer closes the app on an unreadable date or shows two turn-off buttons.
- on screenshots, the off switch no longer shows when screenshots are already off.
- "add more" searches before the source list loads no longer say "nothing matched" when offline or waiting for a journal update.
- calendar check times, event counts, and glow sensitivity now follow your phone's language and number format.
- calendar wait messages now say "events" instead of "notes", and "connect a journal" buttons now say "connect your journal".

## [2.1.77] - 2026-12-20

### Added

- the "connect your journal" screen and the scan screens now have "show me where", which shows where to find "pair a device" in your journal's dashboard.
- "create your journal" and "send yourself the link" now ask which computer your journal will live on (mac, windows or linux) before they open that computer's setup page or share its link. if your phone can't open the page or the share menu, the link is shown so you can select and copy it.

### Changed

- a new install opens on a short welcome until you tap "let's start remembering" or confirm a journal. "let's start remembering" takes you to home, where you can turn on audio, screen and location before you connect a journal. setting up folders, calendar and screenshots waits until your journal is confirmed.
- before a journal is connected, home and status show how many memories are waiting on this device. until your journal is confirmed, files waiting in import show when they were saved and how big they are.
- on the "your journal" screen, "i already have one" is now "i already have a journal", and its connect button opens the "connect your journal" screen first instead of going straight to the scan screen. "open the setup page" is now "create your journal".
- with no journal connected, a tile link or a link into your journal opens the "your journal" screen, and a glow shortcut (on phones that support glow) opens glow's page, which says to connect your journal. the search in "add more" says to connect a journal when it finds nothing.

## [2.1.76] - 2026-12-19

### Added

- if your phone is paired on the newer connection (where you confirm your journal's mark), you can now turn journal notifications on and off, send a test notification, and get notifications from your journal. before, the notifications screen showed only the link to android settings. turning notifications off, or unpairing, clears the notification setup your phone saved.

### Changed

- the glow guide now shows short animated steps in place of a block of text, with a button to pause them.
- tapping near the top or bottom edge of a glow now returns you to voice, as the left and right edges already did.

### Fixed

- if a Garmin watch re-sent audio from the start after missing a reply, your phone could keep only the earlier part while the solstone app told the watch the rest had arrived. the app now checks each re-sent piece first, and if two different recordings share an ID both stay on your phone, waiting for your journal.
- when a deleted Obsidian note is missing on two checks in a row before a five-minute segment closes, the solstone app now drops all waiting changes for it from any still-open segment (before, changes waiting in an earlier open one could still go into your journal). a note not yet in a closed segment stays out of your journal; for one already in a closed segment, only a removal notice for its last included name and folder goes into your journal instead. segments already closed and waiting to sync are unchanged.
- when you remove or update a tile in your journal while it's open on your phone, your phone now closes it soon after.

## [2.1.75] - 2026-12-18

### Added

- the solstone app now includes android app shortcuts to "start or stop audio" and "open your journal", plus "open a glow" (voice) and "type a glow" (typing) on android 11 and newer with a supported Android System WebView. press and hold the solstone icon to use them or pin them to your home screen.
- you can now add Quick Settings tiles for "audio", and for "glow" on android 11 and newer. tapping "audio" starts audio without opening the app once microphone access is on, or stops it right away. starting from a locked phone asks you to unlock first.
- once your journal is updated, you can pair with it on a newer connection, confirming your journal's mark before pairing finishes. existing pairings keep working without changes. a phone paired on the newer connection doesn't get notifications from your journal.

### Fixed

- longer glows now reach your journal in five-minute sections.
- after you paired with a different journal, the solstone app could leave an item out of the waiting count and offer to remove it while it was still waiting to sync.
- sync and imports now try the next address for your journal sooner if the first one doesn't respond.

## [2.1.74] - 2026-12-16

### Changed

- the solstone app now uses less battery while open or in the background and keeps screens more responsive. checks on chosen folders also finish faster, including after you've used glow.

### Fixed

- if android stopped the solstone app while it was updating your saved pairing details, reopening the app could leave your journal's mark unavailable and ask you to pair again. the app now skips saving pairing details when nothing has changed and recovers cleanly if android stops it partway through an update.

## [2.1.73] - 2026-12-15

### Changed

- the solstone app now reaches your journal through shared connection code, in place of code of its own. connections through the relay sol pbc runs now check the relay against the trusted certificate issuers built into the app, not the ones on your device.

### Fixed

- when you open an invite and your journal has stopped or removed this phone's pairing, the app now takes you to pair again and keeps the invite, instead of showing a general failure.
- when your device is on a network but can't reach your journal on its saved addresses, status now explains what may have happened and offers "pair again". scanning a fresh pairing code or opening a pairing link from that same journal now reconnects after you confirm its mark, without forgetting your journal first, and keeps anything waiting on this device.
- status on home and when opened now shows pulsing "syncing" only while data is moving to your journal, and steady "waiting" when items are queued between transfers. the waiting count in status includes only items ready to go to your journal, and items from more than one source appear under their main source only.
- delivery errors from your sources that you can't fix on your own no longer stay counted as waiting in status or show "needs attention" on home or error notes on source pages. ones that can recover retry on their own, and technical details lists held copies with a remove option where safe.

## [2.1.72] - 2026-12-14

### Added

- when paired with a journal that supports glow, on android 11 or later with a current Android System WebView, pull down on home to open a glow. speak a thought or tap the middle to type. your front camera starts on by default. swipe up to finish, and what you share goes into your journal.

### Fixed

- recent imports now show when a file reached your journal and only mark it complete or failed once your journal confirms the outcome, instead of marking every file as already in your journal.
- the screenshots row in import no longer says screenshots come in on their own before you set them up.
- watch issues now show on home, and the watch page offers a way to fix them instead of replacing them with journal connection messages. this covers an outdated app, Google Play services needing an update, or on Garmin a missing watch app or full watch storage.
- location now tells you when location is off on your device and offers "open location settings". camera now shows "needs attention" after repeated failures, while staying quiet when another app is using the camera.
- screen no longer shows "needs attention" for low storage while it's off, no longer says "you paused this" when your screen locks, and lets you dismiss a past screen error.
- a source that stopped while the app is running now says "intake stopped unexpectedly" instead of saying your device restarted. errors saving your audio setting or stopping intake no longer mark unrelated sources as needing attention, and affected sources now offer "try again" or "start intake again".
- imports now retry on their own when your journal is busy or an upload expires, and interrupted imports show on home and in status even when no other imports are waiting. imports waiting on pairing or a journal update no longer show "needs attention", and waiting imports offer "pair again" or "connect a journal" when pairing is needed.
- calendar, Obsidian, and folders no longer show "needs attention" on one-off background read errors. folders now shows photo issues and full storage on home instead of keeping them under "running quietly", and offers "manage local storage" when storage is full.
- when paired, sources starting up no longer say "connecting to your journal" and say "getting ready…" instead.

## [2.1.71] - 2026-12-13

### Fixed

- opening a new invite could bring up an older one if your phone couldn't save the new invite. you'll now see how to try again. your phone also tells you if it couldn't remove a saved invite.
- if you turned off transcripts for a folder, a transcript could still come into your journal as a document after the file couldn't be read. the solstone app now checks again whether the file is a transcript.
- an import could look finished too soon. the app's copy of the import now stays on your device until your journal confirms receipt.
- the folder settings now explain which files the app skips and when only a file's name and details go into your journal.
- when you cancel a paused journal export, the solstone app now leaves the file alone if its size differs from what the app saved. it can't detect edits that keep the file the same size.

## [2.1.70] - 2026-12-12

### Fixed

- if a chat or transcript export has a part the solstone app can't read, it no longer comes into your journal as a document. only its name, size and details can come in.

## [2.1.69] - 2026-12-10

### Added

- when paired with a journal that supports photo selection, photos from chosen folders on your device on android 8 to 13 can now keep where they were taken when they come into your journal. on android 8 and 9, photo locations come in with no extra prompt. on android 10 to 13, the solstone app asks once before android's permission prompt when you set up a photo folder, and still reads only the folders you choose. if you skip, say no, or already have a photo folder set up, photos still come in, though android may leave out locations. you can turn photo locations on later in that folder's photo settings.

### Changed

- the photo folder screens in the solstone app on android now follow your device's language in latin american spanish, german, italian, french, thai, hindi, telugu, burmese, and simplified chinese.

### Fixed

- photo details from a photo folder you've paused, and from every photo folder while you've stopped intake, no longer go into your journal, and those folders no longer show as scanning.
- if your device is set to traditional chinese (taiwan, hong kong, or macau), the solstone app and its notifications no longer show simplified chinese. they use your next language, or english.

## [2.1.68] - 2026-12-09

### Added

- when paired with a journal that supports photo selection, photos from chosen folders on your device on android 14 and newer can now keep where they were taken when they come into your journal. the solstone app asks once before android's photos and videos prompt when you set up a photo folder. choosing "Allow all" keeps photo locations, and the solstone app still reads only the folders you choose. if you skip, say no, or already have a photo folder set up, photos still come in without locations and you can turn photo locations on later in that folder's photo settings.
- opening a link from your browser to return to the solstone app on android now brings the app to the front and opens your journal when it's connected, keeping your current page if your journal is already open.
- when paired with a journal that supports photo selection in folders, the solstone app on android lets your journal choose from photo details which photos to bring in, as small previews by default. new folders start with this on for new photos, while existing folders stay as they are until you turn it on. older photos stay untouched unless you include them after reviewing your journal's estimate. in folder settings, you can also set a folder as a mixed folder or a personal photo collection and choose whether to keep the full-size photo files android makes available going forward.

### Fixed

- when you switch away from the solstone app and come back, the app now reopens the journal page you were on if android cleared it in the background. pages in your journal are also less likely to hit a connection error.

## [2.1.67] - 2026-12-08

### Added

- the solstone app on android (including notifications) now follows your device's language across nine additional languages: Latin American Spanish, German, Italian, French, Thai, Hindi, Telugu, Burmese, and Simplified Chinese. legal notices and anything not yet translated stay in English.

### Fixed

- on android 8 to 11, the app no longer closes a few seconds after you open it.

## [2.1.66] - 2026-12-06

### Changed

- the view that shows your journal inside the solstone app now opts out of the usage statistics android's built-in web view can send to Google.

## [2.1.65] - 2026-12-05

### Changed

- as a precaution, your journal in the app now checks the random address it uses on your phone in a way that takes the same time however close a wrong guess is.

## [2.1.64] - 2026-12-05

### Changed

- home now focuses on what is active on your phone: audio, camera, and screen stay on home, while background sources that are off live in "add more" until you turn them on. when several sources are running, background sources running normally fold into a collapsible "running quietly" card; anything that needs attention stays visible on home.
- "add more" now includes search across sources on this phone. once your journal is updated, it also searches journal syncs (like email, Granola, and Plaud), imports from other apps, and sources on your other paired devices.
- when one import is waiting for your review and nothing else is waiting on your phone, tapping "import" on home opens it. otherwise, imports waiting for review show at the top of import.

### Fixed

- with dashboard lock on, turning your phone no longer asks you to unlock the dashboard again.

## [2.1.63] - 2026-12-04

### Changed

- if dashboard lock is on but your phone has no screen lock, the solstone app now tells you that your journal PIN still locks the dashboard, if you set one.

## [2.1.62] - 2026-12-03

### Added

- turn on dashboard lock under "this device" in the solstone app. when the dashboard is locked, use your fingerprint, face, or screen lock to open it.
- you can now share a Markdown note with its attachments.

### Fixed

- if the app briefly couldn't read its list of waiting imports, it could discard its copy of an import that hadn't reached your journal yet. those copies now stay on your phone until they arrive.
- shared links and photo captions keep their text.

## [2.1.61] - 2026-12-01

### Fixed

- when a pairing link or code lists several addresses, pairing now starts trying the next address much sooner if an earlier one doesn't answer, and gives up much sooner if none of them answer.

## [2.1.60] - 2026-11-30

### Changed

- checks on chosen folders with images in them finish faster: the solstone app now skips re-reading unchanged images across checks and restarts, and skips reading images altogether when screenshots, photos, and other files are all off.

### Fixed

- a folder you're setting up shows what it holds again when you come back to it after the app restarts or after you pair with a new journal, instead of staying on "checking this folder…".
- pairing directly with your journal after the pairing window has closed now tells you the window closed, instead of saying pairing didn't go through or that your journal couldn't be reached.

## [2.1.59] - 2026-11-29

### Fixed

- when your journal is too old for folders, choosing a facet for a folder now asks you to update your journal first, instead of saying your journal is offline.

## [2.1.58] - 2026-11-28

### Added

- once your journal is updated too, you can choose folders on your phone to bring notes, documents, transcripts, screenshots, photos, and file details into your journal. you choose what comes in, preview it first, and decide whether to bring in older files or start from today. pausing a folder holds its changes on your phone until you resume.

## [2.1.57] - 2026-11-27

### Added

- once your journal is updated too, exporting a copy from your journal saves straight to the file you pick on your phone and checks the saved file. a notification shows progress with pause, resume and cancel controls, and you can resume where it left off after a pause or connection drop.

### Changed

- sending audio and screen recordings to your journal uses less memory on your phone.

### Fixed

- large file imports can now get moving again on a slow connection after a transfer stalls.
- imports now go to your journal over a wi-fi network that reaches it but has no internet connection. before, they waited for the internet to come back.

## [2.1.56] - 2026-11-26

### Added

- once your journal is on 2.0.91 or later, large files you import now send in pieces and pick up where they left off after a network switch or restart, with live progress on the import tile and in import. on android 14 and later, a notification shows progress while a large file sends and lets you cancel it.

### Fixed

- if you delete a screenshot while it is waiting to sync, the solstone app now drops it and removes its waiting copy on this device. before, that screenshot could still go into your journal later.

## [2.1.55] - 2026-11-25

### Fixed

- an import waiting on your phone now goes into your journal when your connection returns, and if a brief interruption stops it, the solstone app tries again after 15 seconds instead of 15 minutes.

## [2.1.54] - 2026-11-24

### Changed

- when you replace a device after pairing, each device in the list now shows when it last reached your journal, or when it was paired, so devices with the same name are easier to tell apart.

## [2.1.53] - 2026-11-23

### Added

- once your journal is on 2.0.89 or later, an import that waits for you to look it over before it starts, like an Apple Health export, shows as ready to review on the import tile. "review in your journal" opens it there. this device keeps its copy until you start it, and if the waiting copy in your journal expires, you can send it again from here.
- your recent imports show when each one reached your journal, and tapping one opens it there.
- once your journal is on 2.0.89 or later, signing in to Plaud from your journal's settings opens a sign-in tab over the app.

## [2.1.52] - 2026-11-22

### Added

- where the law asks for it, the solstone app from Google Play now asks Google Play for your age range when it starts. if you're under 13, the app stops, and if a parent or guardian needs to approve this version, it waits until they do. your age range is never saved or sent anywhere.

## [2.1.51] - 2026-11-21

### Added

- once your journal is updated, when Obsidian notes or calendar events from another device go into your journal, your phone or tablet shows which device they come from. you can still set up either one on this device too.
- once your journal is updated, choosing a file on its import page opens your phone's own file picker. the file is saved on this device first and goes into your journal from there, so it still arrives if you close the journal window straight away.
- the import tile has a new "more imports" row that opens your journal's import page for exports from other services.

### Changed

- you can add any kind of file from the import tile or the share sheet, where before the app turned some files away. your journal works out what each one is.

### Fixed

- a photo you share with text now waits on this device until your journal is on 2.0.86 or later, instead of reaching an older journal without the text.

## [2.1.50] - 2026-11-20

### Fixed

- sharing a HEIC photo from your phone now keeps the date and time it was taken when the app converts it to JPEG, so it lands on the right day in your journal.
- once your journal is on 2.0.86 or later, text you share alongside a photo now travels with the photo as your note instead of being dropped.

## [2.1.49] - 2026-11-19

### Fixed

- the question that asks whether this phone is replacing one of your devices now looks like the rest of the solstone app, with one cancel button where it showed two.
- on a new install, the solstone app no longer adds a "from your journal" category to android's notification settings before you turn on notifications from your journal.

## [2.1.48] - 2026-11-17

### Fixed

- if the connection to your journal goes quiet while your phone is syncing through the relay sol pbc runs, the solstone app now stops waiting and tries again on its own. before, it could stay stuck there, and everything after that sync stayed waiting on your phone.

## [2.1.47] - 2026-11-16

### Fixed

- a journal link you open from ChatGPT now takes you to that place in your journal. before, the solstone app said the link wasn't valid.

## [2.1.46] - 2026-11-14

### Changed

- the solstone app uses less battery while it runs in the background.

### Fixed

- on android 14 and later, when you dismiss the solstone app's notification, it stays dismissed until what it shows changes. before, it came back within seconds.
- the home screen opens at the top, with your sources first. before, it could open scrolled to the end, past them.

## [2.1.45] - 2026-11-13

### Added

- journal links now open in the solstone app.

### Fixed

- try again keeps the page you were opening when your journal couldn't be reached.

## [2.1.44] - 2026-11-13

### Fixed

- when imports still on this device aren't going to your journal, import now says just that. before, it said they wouldn't go on their own, but an import your journal turned away goes again on its own once your journal is updated.

## [2.1.43] - 2026-11-12

### Fixed

- when you pair this phone with a new journal, or with your journal again after unpairing, your Obsidian notes go into it. calendar and screenshots go back to "ready to set up" and bring nothing in until you choose how far back to start, as when you first turned each one on. before, only notes you changed afterwards reached the new journal, and calendar brought in nothing from before you paired.

## [2.1.42] - 2026-11-11

### Added

- audio from a session you start on your wear os watch can now reach your journal through this phone.
- add screenshots as a source to bring the screenshots you take on this phone into your journal.

### Fixed

- a finished recording shorter than a second now counts. status and the source page say less than a minute, instead of nothing yet.
- status lists what is waiting, then each source, then the details about your journal. at larger text the list scrolls, so those details stay in reach.

## [2.1.41] - 2026-11-10

### Added

- bring notes from an Obsidian vault on android into your journal. choose a vault in device storage; the app checks it when open and in the background.
- status shows how much each source has taken in so far, and when it last did. the same two lines are on each source's page, on calendar, and on import.

### Changed

- a source that needs attention says so on its tile. that line is no longer repeated under the greeting.
- the import tile now looks like the other tiles. each row in "add more" now shows its source's icon and state, in the same word its tile uses.

### Fixed

- on a tablet, status shows your journal's version and connection details. technical details and import open from there. before, they read "unknown" and a dash, and technical details didn't open.
- your journal in the app now follows your phone's light or dark setting. it was always dark, even with the phone in light mode.
- changing your phone's light or dark setting no longer closes your journal. it stays open on the page you were on.
- after you finish or cancel a pairing link opened from outside the app, updating or reopening the app no longer opens that link again.

## [2.1.40] - 2026-11-07

### Changed

- your journal in the app now keeps what it loaded last time, even after the app restarts, instead of loading everything fresh each time you open it.

## [2.1.39] - 2026-11-06

### Changed

- before you connect a journal, the app shows one setup screen: set up a journal, or connect the one you already have. it says what happens to what you share until you do.
- the empty "your · journal" mark is now easy to see on any background.

## [2.1.38] - 2026-11-05

### Fixed

- your journal opens faster away from home, and no longer takes half a minute when an address the app saved stops answering.
- after your phone has been asleep, the connection status in the app no longer shows a "connected" left over from before. opening the app checks your journal right away, instead of trusting an answer from before the sleep.
- the home-screen widget no longer keeps saying "connected" or "connecting…" when no source is on. it shows the connection while audio, location, camera or screen is on, and the app still shows it.

## [2.1.37] - 2026-11-04

### Added

- when something other than your journal answers, the app now tells you and shows both marks to compare.
- you can now pair again when something other than your journal answers at its address. if you do, answering "that doesn't match" keeps your current pairing.

### Fixed

- when your journal stops accepting this phone, the app now says so and offers to pair again, instead of showing offline.
- the connection status in the app and on the widget no longer flips between connected and offline. one slow check no longer shows offline, opening the app checks again, and while it's finding your journal it says "connecting…" instead of "offline". a journal that answers while it's having trouble now shows as connected, or as syncing when something is waiting.
- your journal in the app no longer loads one piece at a time while it is showing live updates. on our test phone it opened about a fifth faster, and moving to another view no longer waits for a slow page to finish.

## [2.1.36] - 2026-11-03

### Fixed

- this is a security fix, please update. someone who got you to use a pairing link or code they had forged could show your real journal's mark on this phone, so it looked right when you were asked. if you went ahead, what was waiting on this phone, and what the solstone app took in after that, could have gone to them instead of your journal. if you opened your journal in the app, you were in theirs, and what you typed or saved there went to them too. if you had notifications on, they could send this phone notifications that looked like they came from your journal. pairing now refuses a journal claiming to be a different one from the one the link or code points to, and the mark you're asked to check is worked out on this phone, so a forged link or code can't just copy your mark. if the mark doesn't match, stop. if you paired before this update, compare the mark on this phone with the one in your journal's network app, and forget this journal if they differ. until you do, what the solstone app takes in can keep going to them, not your journal, and they can still send this phone notifications.
- your journal's mark now shows after a restart, even if you continued past the check. when it can't be worked out, the app says the mark is unavailable, not that your journal isn't set up.
- if the app can't save your answer to the mark question, it now says so. before, the button seemed to do nothing.
- your journal's mark now has the same line weights as in your journal's network app.
- with TalkBack on, a journal waiting for you to confirm its mark no longer reads as not set up.

## [2.1.35] - 2026-11-01

### Changed

- your screen no longer goes into your journal while your phone is locked or its screen is off, so the lock screen and its notification previews stay out of it. when you unlock, your screen picks up again on its own. if android itself ended the screen share when you locked the phone, you start it again as before.

## [2.1.34] - 2026-10-28

### Changed

- your screen now goes into your journal as one picture a second, the same as on a computer. before, it was fifteen a second.

## [2.1.33] - 2026-10-27

### Fixed

- if location or the camera was on and the phone took more than a few seconds to save a recording at the end of a five-minute stretch, that recording could be lost. the phone now waits for it.
- a recording you start partway through a five-minute stretch now begins in your journal when you started it, even if location or the camera was already on, so short recordings no longer overlap or put your words minutes before you said them. thanks to @dvanduzer for the report.
- if location or the camera was on, a recording you stopped could wait on your phone for up to five minutes, or until you next picked the phone up. it now starts on its way to your journal as soon as you stop it.
- on phones that use 16 KB memory pages, the part of the app that secures its connection to your journal could close on its own. this release resolves that, and the app is now a smaller download.
- if audio keeps failing to start, its tile now says it needs attention and offers a way to try again.
- the notice about an unfinished item clears after you open status. the item stays on your phone.
- a file over about 1 MB that you shared to your journal could stop partway on its first try, then wait at least fifteen minutes before the phone tried again. it no longer stops that way.
- with TalkBack on, a source tile that needs attention now reads why after its state, and so does a tile that paused without you pausing it.

## [2.1.32] - 2026-10-25

### Fixed

- the status said "audio was interrupted" or "there's a gap in your journal" and kept saying it. now, when something already on your phone can't reach your journal, the status says there's a gap and which day, and the notice clears once you've opened the status.
- after one interrupted recording, your screen source could keep saying "the recording couldn't be saved" whenever it was off. now it says that only when the latest recording fails.

## [2.1.31] - 2026-10-24

### Changed

- calendar events that go into your journal now include the name of the account their calendar belongs to.
- when you set up calendar, every calendar starts off, and so does one that shows up on your phone later. you switch on the ones you want before anything comes in. the calendar page now says that what's already in your journal stays when you pause or switch a calendar off.

## [2.1.30] - 2026-10-22

### Added

- calendar is a new source. while it's on, the solstone app takes in events this phone can read, including notes, places, invitees, holidays, and birthdays, and they go into your journal. you choose which calendars and how far back before anything goes in. with an older journal, those events stay on this phone until your journal can take them.

## [2.1.29] - 2026-10-21

### Changed

- when something you added to your journal has to wait and try again later, the event log now says which step it was on and why.

## [2.1.28] - 2026-10-20

### Added

- you can now send photos, PDFs, audio and text to your journal: share them from another app, or pick photos and files in import. when you share, nothing is saved until you tap "add to your journal". what you add stays on this device until your journal has it, and import shows what's still here and why. your journal needs version 2.0.52 or later to bring them in. thanks to @dvanduzer for the plan this follows.

### Fixed

- a brief problem on your journal's side no longer sends you to pair again.
- if something other than your journal answers at one of its saved addresses, the phone now goes on to its other ways of reaching your journal in the same try.
- the phone now shows your journal as connected only when your journal has accepted it.
- if your journal keeps refusing this phone, the phone now stops trying to reach it until you pair again.

## [2.1.27] - 2026-10-19

### Changed

- "set one up", and the install link you can send yourself, now open the steps for starting a new journal.

### Fixed

- while pairing, the mark check now shows only its two answers. "scan again" and "get help" appear after you say the mark doesn't match, and "scan again" opens the scanner.
- if this phone's pairing is missing what it needs to reach your journal, the home-screen widget shows "needs attention" again rather than "on".
- when you open your journal in the app, changes you save there now reach your journal. before, saving a change there didn't go through.

## [2.1.26] - 2026-10-18

### Changed

- before you've connected a journal, "set one up" is now the main button, and "i already have one" explains what to scan before android asks for the camera.

## [2.1.25] - 2026-10-17

### Added

- if you open solstone before setting up a journal, you can now open the setup page, send yourself its link, or connect a journal you already have. sources you turn on can work before you connect a journal, and what they take in waits on this device until you do.

### Changed

- pairing links now open the pairing screen. you can paste a link as well as scan a code, and if the mark doesn't match, you can scan again or get help.

## [2.1.24] - 2026-10-16

### Added

- screen is a new source. while it's on, the solstone app takes in video of the app or screen you choose, including while you use other apps, and it goes into your journal. android asks each time you turn it on, and you can stop it from the app or from android's own controls. after your phone restarts, screen stays off until you turn it on again and choose what to share.

## [2.1.23] - 2026-10-13

### Fixed

- turning off notifications from your journal now also stops notifications that hadn't shown yet from appearing. this works even while your phone cannot reach your journal.

## [2.1.22] - 2026-10-09

### Fixed

- when you pair, your phone now saves every address your journal offers, and tries each one in turn when it connects. with journal 2.0.38 or later, it also saves your journal's current addresses each time it connects, so it can reach your journal at them later without pairing again.

## [2.1.21] - 2026-10-08

### Added

- the camera's tile and its page now say that while it's on, the solstone app takes a photo from your rear camera every minute and adds it to your journal. its page tells you this before you turn it on.

### Changed

- forgetting your journal, unpairing your phone, or stopping a pairing when the app asks you to confirm your journal's mark no longer warns you that your journal may still list your phone. if your phone can reach your journal right then, it tells it, and it forgets the journal either way.

### Fixed

- when a source is off and a journal is paired, its page now reads "intake is off. turn it on any time." when you've paused it, it reads "you paused this. resume to start intake again." before, it said it wasn't sending to your journal, even while what it had taken in before you turned it off was still going into your journal.
- the home-screen widget now fits its text to the space available, at its usual size or with large text. tapping its text now opens the app. its switch now uses the app's colors, and you can tell when it's off.
- the question about replacing a device is now skipped when your journal lists no other paired device. it still appears when another device is listed.
- while a new pairing waits for you to confirm your journal's mark, the home screen and settings › your journal show "your journal" instead of that mark. they used to show the mark before you'd confirmed it.

## [2.1.20] - 2026-10-07

### Added

- after you pair your phone with a journal and confirm its mark, the app asks whether this phone is replacing one of your devices. you can keep both, or choose the device it replaces: your phone then carries on that device's name and history in your journal, and the device you chose can no longer reach your journal. if you close the question without answering, settings › this device shows "device choice" until you do.

## [2.1.19] - 2026-10-05

### Fixed

- pairing your phone with your journal on windows could fail after the journal added the device. the app now keeps the pairing and lets you confirm your journal's mark.
- forgetting your journal or unpairing this device in the middle of a sync could let your phone keep sending to the journal you just left. it now stops there once what was already on its way finishes, and anything still waiting goes to the journal you pair next.
- a moment on its way to your journal when you unpaired could stay on your phone for good, and the waiting count never got back to zero, even after you paired again. it now goes to the journal you're paired with, or the one you pair next, once you've confirmed that journal's mark.
- moments your old journal had trouble taking could wait hours before your phone sent them to the journal you paired next. they now go to it right after you confirm its mark.

## [2.1.18] - 2026-10-04

### Changed

- settings › your journal no longer shows a label. your journal's mark is its name, and TalkBack reads it when you open your journal.

## [2.1.17] - 2026-10-03

### Fixed

- updates and unexpected stops could leave up to five minutes of audio out of your journal. unfinished audio now stays on your phone for recovery when the app next starts.
- old interrupted audio still on your phone that cannot be recovered now shows "audio was interrupted" instead of "all caught up".

## [2.1.16] - 2026-10-03

### Added

- settings › about solstone now shows two lines you can copy with one tap: this app's version and build with your android version, and your journal's version. if copying doesn't work, you can select the text and copy it yourself.

### Changed

- when you report a problem from the app, the support page opens with those same two lines filled in, and you can check or change them before you send. before, a report didn't say which version of your journal you use.
- when you open your journal in the app, links to other websites now open in your phone's browser. before, the app said the link wasn't available in the app.

## [2.1.15] - 2026-10-02

### Fixed

- while your journal's mark is still loading, the pairing prompt shows that it's still connecting to your journal instead of a placeholder mark. if the mark can't be checked, it asks whether to continue or cancel pairing, instead of asking you to say it matches.
- if your journal's mark couldn't be checked earlier, for example while your phone was offline, the pairing prompt checks again when you open it. before, it kept showing "mark unavailable" even once your phone was back online.
- while a pairing waits for you to confirm your journal's mark, the app's status, the status screen and the widget say so, and the status screen can ask you again. before, they could read as connected or syncing while nothing was going to your journal.

## [2.1.14] - 2026-09-30

### Fixed

- this is a security fix: when you pair your phone with a journal, nothing you've kept on it goes to that journal until you confirm it's your journal. before, what you'd kept could start going to it as soon as pairing finished, even to a journal you then said wasn't yours. if you paired before this update, you won't be asked.
- moments you kept with version 2.1.13 didn't reach your journal. they stayed on your phone, and they go into your journal once you install this update.
- leaving the app while another app was using the microphone, such as a screen recording with sound, could mark every source as needing attention, saying intake couldn't start from the background. it stayed that way until you stopped intake and started it again, even though intake kept running. now your audio source says why it's paused, instead of saying you paused it, and the other sources stay on. audio picks up again on its own once the microphone is free again or access is back on.
- the pairing scanner now reads your journal's code from farther away. before, you might have had to hold your phone much closer than the on-screen guides suggested, and try more than once.
- if you stop and start intake again within a few minutes, moments from that stretch are no longer lost before they reach your journal.
- after you change time zones, each new moment goes into your journal under your new local time. before, the app kept the time zone it had when intake started.
- if a saved moment on your phone is damaged, the app now leaves it where it is and starts intake anyway. before, one damaged moment could keep intake from starting.

## [2.1.13] - 2026-09-29

### Changed
- your phone's back gesture or back button now takes you one page back in your journal. on the first page, it closes your journal.

### Fixed

- with Arabic or Persian as your phone’s language, moments now reach your journal.

## [2.1.12] - 2026-09-27

### Changed
- the confirmations for unpairing and forgetting your journal now say where anything still waiting goes: to the journal you pair next.

### Fixed
- copying apps and data to a new phone no longer brings the solstone app's data along. before, that included anything still waiting, a second copy of what your old phone still had. now that stays only on your old phone, so let it reach your journal before you reset that phone, and pair the new phone the usual way.

## [2.1.11] - 2026-09-25

### Fixed
- turning off your last source now stops intake and removes its ongoing notification. if another source is still on, it keeps running.
- if android no longer asks for a source's permission after repeated denials, the app opens android settings for the app so you can allow that source there. when you return, it starts without another tap.

## [2.1.10] - 2026-09-25

### Added
- you can now turn on notifications from your journal, under notifications. your journal encrypts each one to your phone's own key, and turning them off tells your journal to stop sending them.

### Changed
- what the solstone app takes in now goes into your journal right after each five-minute part is finished, while your phone stays in reach of your journal. before, it waited for the app's next regular sync, which could be 15 minutes or more away.

### Fixed
- stopping intake from the notification now asks your phone to send anything waiting to your journal right away. before, it could wait until the next regular sync.
- rarely, after you stopped intake, the ongoing notification stayed and still read as on. now it goes away when you stop intake.

## [2.1.9] - 2026-09-24

### Changed
- the solstone app now removes what it took in from your phone as soon as your journal confirms it has all of it, or that you removed it from your journal, instead of keeping it up to your local storage limit (4 GB unless you changed it). the local storage screen is gone; when your phone is full, "manage local storage" opens your phone's own storage settings. anything an earlier version kept goes from your phone after this update, once your journal has confirmed it.
- the solstone app checks its connection to your journal far less often while it runs, so it uses less battery and data.

### Fixed
- fixed cases where a failed pairing change made your phone ask to pair again after a restart.
- rarely, your phone could lose its pairing and need to be paired with your journal again. it stays paired now.
- the syncing count on your phone could stay up, because larger things waiting to go into your journal kept retrying and didn't catch up. they land in your journal now.
- with the app open, the syncing count could stay at an old number until you left and came back. it now changes as things land in your journal.
- after you forgot a journal the app couldn't reach and paired another, it could keep showing `your journal still lists this device`. that note now goes away once the new journal is paired.

## [2.1.8] - 2026-09-24

### Fixed
- what the solstone app took in could be removed from your phone without a check that all of it had landed in your journal intact. for anything that goes into your journal from this version on, the app removes it from your phone only after every file has landed in your journal exactly as your phone saved it.

## [2.1.7] - 2026-09-23

### Changed
- a relay pairing link whose address text is malformed is now refused when you paste or scan it.

## [2.1.6] - 2026-09-22

### Changed
- the pairing scanner now shows four corner marks in the middle of the screen, so you can see where to point the camera.
- the screen that asks you to confirm your journal's mark now uses the app's own colors and type, with a line explaining where to compare it, and clearer yes and no buttons.

### Fixed
- a pairing link that can't reach your journal now tells you so with a way to try again, instead of leaving you on a screen with no way forward.

## [2.1.5] - 2026-09-21

### Changed
- opening your journal shows its mark as a title line rather than a full card, leaving more room for the journal itself.
- your journal's fingerprint now appears only under technical details, instead of being listed twice.
- settings › your journal no longer repeats how the phone connects, and now shows your journal's label.
- pairing now asks you to confirm that your journal's mark matches before it calls the connection done. if it doesn't match, the phone tries to remove the connection and tells you if the journal may still have this phone listed.
- the screens for connecting a journal and managing local storage now use the app's own buttons and text instead of android's defaults.

### Fixed
- the camera now shuts off as soon as pairing finishes. it was left running behind the screen where you confirm your journal, so on phones that show a camera indicator yours stayed lit. nothing it saw went to your journal.
- when a journal is on a public IPv6 address, a pairing failure no longer tells you to check your wi-fi.
- an IPv6 address no longer runs straight into its port number, so you can tell where the address ends.
- the status card on the phone now spans the full width between the screen's margins, so the greeting behind it no longer shows beside its edge.
- an off switch draws a lighter outline than it did, so it sits back from the things around it.
- the pairing scanner now fills the screen, with what to do written across the bottom, instead of showing a small window part way down the screen.
- scanning a pairing code no longer replaces a journal this phone is already connected to. the app tells you to unpair first, or to get the current journal reachable.

## [2.1.4] - 2026-09-20

### Changed
- connection details now say how your phone connects to your journal, and name a relay as run by sol pbc only when it is.

## [2.1.3] - 2026-09-20

### Added
- forgetting a journal or unpairing this device now asks your journal to drop this device before the pairing goes away on the phone, and tells you if your journal kept its record. before, the journal kept it either way and you had to remove the device there yourself.
- `check connection` now shows what it found: `checking…`, then `reached your journal` or `couldn't reach your journal`. it ran the same probe before and showed you nothing.

### Changed
- the row that says how the app reaches your journal now says `straight to your journal` or `through the relay sol pbc runs`, and names both when both are open. it used to say `direct`, `relay`, or a dash. it is also called `how it connects` now instead of `where it lives`, on the home screen and in `settings › your journal`.
- the confirm for forgetting a journal or unpairing this device now covers what the solstone app has taken in on this device and hasn't gone into your journal yet.

### Fixed
- `intake: running` showed on a fresh install over a screen where every source said `ready to set up`. it now reads `on` only when intake is actually running.
- the journal you open inside the app now keeps up to date. a card saying the connection was lost sat over the journal's home, and its live sections never updated.
- the journal's own tabs inside the app sat under the system navigation bar and couldn't be tapped. tapping search hit the system bar instead.
- the event log held nothing you did. what you do in the app reaches it now, and the empty state says what the log is for instead of showing a dash.

## [2.1.2] - 2026-09-19

### Added
- once you're paired, tap your journal's mark at the bottom of the home screen and your journal opens inside the app, through the same paired connection the app already uses.
- a welcome card on the home screen of a fresh install, with one button to connect a journal.
- settings now has: your journal's details with check connection, pair a new journal and forget this journal; this device's storage and haptics; notifications, with a test notification; an event log and problem reports. settings › your journal no longer says `not paired` when you are paired.

### Changed
- a pairing link can now point at any address you can reach your journal at, not only one on your local network. pairing over the internet works the same way as pairing at home: the link still carries your journal's fingerprint, and your phone still checks it before trusting anything. if pairing can't reach your journal at a public ip address, the message no longer suggests it's a wi-fi problem.
- the status at the top of the home screen now also shows your journal's version and, when one route is set up, how the app reaches it, with technical details one tap further.

### Fixed
- if you tapped `connect a journal` before the app had ever asked for your camera, you got an error instead of the question. the app now asks for the camera first, and if you say no it tells you how to pair without it. allowing the camera there doesn't turn the camera source on.
- if the app quit on its own right after a successful pairing, while it showed your journal's mark, this resolves it.
- after pairing finished, by link or by code, the screen had no button to move on. it now has a `done` button.

## [2.1.1] - 2026-09-18

### Added
- pairing now shows your journal's mark when it succeeds, so you can check that your phone connected to the journal you meant.

### Changed
- you get the app from solstone.app/download/android now, and the file itself comes from updates.solstone.app rather than GitHub. that page also shows how to check the file is ours before you install it. the same bytes stay attached to the GitHub release, under a different filename.

## [2.1.0] - 2026-09-10

### Added
- a source you haven't set up yet now says so. it reads `ready to set up`, takes nothing in, and isn't something needing your attention.

### Changed
- the solstone app now asks for one permission at a time, from the source you're setting up. the camera screen asks for the camera and nothing else, instead of one tap firing every prompt at once. allowing a source's permission is what turns that source on, so there's no second step to go find.
- notifications now get their own step, after the first source you turn on, and are asked for once. saying no costs you the ongoing notification and every notice about intake, including the one after a restart. intake itself keeps running, and you can turn notifications on later from settings.
- pairing now tells you what happened and what to do next. every failure names a step you can take, and says it the way the solstone app on your iphone does.
- the local storage screen now reads like the rest of the app: how much space is in use, how much your device has left, the limit in force and whether you chose it, and what the solstone app kept in place rather than remove, with the reason it kept it.

### Fixed
- in light mode, a source that was off could look like a source that was on. its switch drew in the same color the app uses for on, so the control and the words disagreed at a glance.
- `setting up` no longer says it's connecting to your journal when no journal is paired yet. it says what's actually true and points you at pairing.
- `intake was stopped by the system` no longer appears for intake that never started. on a fresh install, while you were still working through the permission prompts, the solstone app treated intake that had never started as intake the system had stopped.
- `start intake again` no longer appears in the middle of setting up, for the same reason.
- flipping a source's switch now asks for that source's permission, in the same tap. before, the switch only recorded your preference: the screen went to `needs attention: permissions needed`, and granting was a separate button that then asked for everything at once.
- `stop intake` in the notification now stops it. before, opening the app again started it back up without asking you.
- after you press `stop intake`, the sources that were on read `paused` and offer `resume intake`.
- opening the solstone app no longer flashes a white screen first.
- backing out of `connect a journal` or `manage local storage` now returns you to the app instead of an internal diagnostics menu. those two screens no longer draw their own back button; your phone's back gesture is what leaves them.
- the home-screen audio widget no longer uses attention colors for a source that is simply off, or one you haven't set up yet.
- the app no longer calls itself `sol`, or its intake `observing`, anywhere in its own words.
- the pairing scanner now says `point your phone at the code`.

## [2.0.0] - 2026-09-08

### Added
- the solstone app now shows how much space its local copy of your memories uses on your phone and lets you choose a limit. when it needs room, it removes only what your journal has already confirmed; anything it cannot safely remove stays in place, and the app tells you what it kept.
- tapping a pairing link now opens the solstone app on android and starts pairing, whether the app was closed or already open. invalid links are identified, and expired links tell you to create a new one from your journal.
- a redesigned home screen brings together source controls, imports, sync status, settings, and your journal. wider screens keep the overview beside the detail you're working in.
- a new home-screen audio widget shows its current state and lets you turn audio on or off without opening the app.

### Changed
- the solstone app on android now asks only for approximate location and no longer repeats an unchanged position every second in your journal.

### Fixed
- fixed a case where matching material from two sources could be treated as already in your journal after only one source arrived.
- recovery buttons now work when permissions change, access to your journal is revoked, or local storage fills up, taking you directly to permissions, pairing, or local storage controls.

## [0.2.2] - 2026-07-16

### Fixed
- sol no longer re-sends audio your journal has already finished processing. syncing kept sending the same pieces again, quietly costing bandwidth and battery. sol now takes the journal's confirmation as proof and stops; when the journal can't confirm it holds something, sol keeps its local copy.
- the status screen now describes what's actually going on, in plain language, and only claims what sol can verify on your device. something that failed to start no longer shows a fresh start time.
- pairing failures now give a reason you can act on. sol tells you whether your phone was offline or your journal didn't answer, so you know what to check next.
- the permissions screen keeps itself current. status updates in place, the battery setting sol relies on shows its real state with steps for your specific device, and the settings shortcut opens the right page (on some Samsung and Rokid devices it went nowhere).
- the camera preview for scanning your pairing code is no longer distorted. it shows exactly the area sol can read, so lining up the code is predictable.

## [0.2.1] - 2026-07-13

### Fixed
- the app's menu is no longer hidden behind the bar at the top of the screen. on first open everything sol can do is reachable, including granting permissions and scanning the pairing code — both were sitting entirely behind that bar, and the menu was too short to scroll them into view, so there was no way to reach them at all. the screens that looked empty were showing their status in that same covered strip; they read normally now.
- "sync now" no longer does nothing without telling you. if your phone isn't paired with a journal yet, it says so and points you at the pairing code. if it is paired, it confirms the sync was queued — and it doesn't tell you your observations arrived until they actually have.
- the back gesture now goes back. from any screen it returns to the menu instead of closing sol; from the menu it exits, as you'd expect.

## [0.2.0] - 2026-07-04

### Added
- your phone now encrypts the credential and identity it uses to pair with your journal, wrapping them with a key held in the android keystore on your phone. if that file is ever read off your phone, there's no usable key sitting in it.
- your phone now recognizes a shared tailscale network as a direct way to reach your journal, not just the same wi-fi. if pairing failed with a "different networks" message while your phone and journal were both on tailscale, that's resolved.

### Changed
- the app is now sol. sol is the app on your phone, your journal is the memory it keeps, and solstone is the platform they're part of. the launcher name, the icon (now the sol mark), the ongoing notification, and the tips for keeping it running in the background all say sol now.

### Fixed
- two ways your phone's pairing could have been intercepted are now closed. pairing over a relay used to send the one-time pairing secret through a tunnel that didn't check the other end, so a malicious relay could have read it; pairing on a local network could have its certificate check sidestepped. your phone now pins and verifies the far end's certificate before it sends anything, and stops cold if it doesn't match.
- when your phone says your observations are synced, they now really are. it reports caught-up only once everything has actually landed in your journal, recovers uploads that a crash or a sleeping computer left stranded, and retries the failures worth retrying instead of stopping. the first sync after this update may push a backlog it can now tell was never confirmed.
- observations that used to be dropped before reaching your journal now make it in. location was the big one: nearly every session was quietly losing all of it. and a clock change, daylight saving included, can no longer collide in a way that overwrites observations already saved.
- sol runs more steadily on your phone now. it survives a screen rotation without interrupting, picks back up on its own after a restart without you reopening it, and syncs in the background without the app open. the ongoing notification flags when it needs attention instead of always reading as on, and pairing by QR no longer reports success when it didn't happen.

## [0.1.1] - 2026-06-29

### Added
- your phone now sends your journal a small health note each time it syncs, showing its name, version, how long it's been running, and whether syncing is keeping up. it's enough to see at a glance that your phone observer is healthy, and it carries none of what your phone observes with you: no voice, location, or photos.

### Fixed
- if the computer your journal lives on was asleep or offline, syncing from your phone could time out and fail. now your phone keeps its place, and your observations sync as soon as your journal is back.

## [0.1.0] - 2026-06-27

### Added

- solstone for Android, in beta — your phone as an observer for your journal. it
  adds what you say and where you are to your journal and syncs it to sol, the
  keeper that lives there.
- pair your phone to your journal and choose what it observes: voice, location, and
  photos — each yours to turn on or off.
- an ongoing notification whenever solstone is active, so it's always clear when
  your phone is observing.
- your phone talks only to your journal, never to a sol pbc server. your data is
  never sold, never shared.
