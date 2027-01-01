# Project customizations

This Traccar fork runs location-based games with Traccar Tool and the customized
web app pinned by the `traccar-web` submodule.

## Game sessions and execution

- **Server-owned sessions.** Game data model 2 stores sessions, stable member
  identities, tracker and account bindings, managed resources, and game state in
  Traccar. The matching Tool requires game-session API version 26.
- **Session phases.** A session is prepared, open or closed. Members see and
  hear nothing of a session that is not open. An account can be planned in
  several sessions but takes part in one open session at a time, which the
  database guarantees; who played which member and when is recorded. A game
  starts only in an open session, and closing needs a stopped game. Closing
  removes access only, so a session can be opened again. Fields and times that
  fell due meanwhile take effect at the opening.
- **Setup in one call.** `PUT game-sessions/{id}/setup` takes the whole list of
  who plays what, the group names and who sees whose real trackers. The server
  compares it with the session and creates, renames or retires what differs:
  members, trackers, mirrors, groups and links, all of it or nothing. A dry run
  answers the same differences, warnings and refusals without a change
  (`GameSetupService`). It is not possible in a closed session. Operators are told
  with `game-sessions`. Whoever has played a place in the open session gets one from
  which they would see its mirrors only when the old place gets a new number and is
  retired with it (`GameSetupRules`); spectators see no mirrors, and hunters none of
  hunters. A tracker that
  another session uses too stays unchanged; the member gets a new one. Nothing
  else changes members, mirrors and groups of a session.
- **Deleting a session deletes its data in Traccar.** Trackers, mirrors and
  groups that no other session uses go with their positions and events. A request
  works for a few seconds and answers 202 with the devices that are left; repeat
  it until 204 (`GameSessionDeletion`). The first request closes the session and
  leaves it closed, also if the deletion is not finished.
- **Settings that reach Traccar.** Saving a session's settings sets the speed
  limits of its trackers, except those that another session uses too. Who may draw on the map and share drawings follows from
  the settings of the open session; the account's own switch counts only outside
  one.
- **Access follows the members.** The server derives which trackers, mirrors and
  groups an account is linked to from its member, the session's resources and
  its access switches, and changes the links with them (`GameMemberAccess`).
  Nobody is linked to a mirror of themselves, because it would show which pings
  about them were sent. The tracker of a retired member and the mirrors that show
  it leave the groups, so only administrators see them; their tracks stay until the
  session is deleted. Links to anything outside the session stay as they are. Only
  administrators can share a device or group of a session with Traccar's share
  links, and people cannot share at all, because such a link would outlive their
  role and the session.
- **Game control.** One Tool instance holds the server-wide controller lease,
  and one session can be running at a time. The server runs timetables, live
  uploads, hunter relays, break timers, ride and building limits, and the
  planned times of playing fields even if the Tool disconnects. The Tool sends
  one-off ping intents to the server, which applies the game rules and routes
  positions to the appropriate mirror devices.
- **Trackers and mirrors are protected.** Uploads with the `uniqueId` of a mirror
  or of a member's tracker, retired members included, are answered like those of an
  unknown device over any tracker protocol, also with automatic registration, and
  change nothing: only the game writes a mirror's positions, and a tracker takes
  only uploads with a key. Only administrators receive these IDs
  (`GameMirrorDevices`, `ConnectionManager`), and only they receive Traccar's live
  protocol log, also for ordinary devices: its records carry locations in clear, and
  one connection can carry several devices. A device is a mirror when a session
  has a mirror row for it, or when its attribute `traccarToolMirror` is `true`; the
  server creates every mirror with it. Members cannot remove it, nor delete a mirror
  or its positions.
- **Tracker keys.** The own phone app uploads positions with a secret key in
  place of a device ID (`mhk_…`, OsmAnd protocol, stored as SHA-256,
  `GameTrackerKeys`). A position counts if it was recorded between the key's
  start and end, between the first opening and the closing of the session, and
  since the newest reset of its game, even if it arrives later. A new key of the
  same phone starts with its old one, so stored positions still count; the first
  key of a member starts when the person became this member; any other key
  starts when it is made. Every other upload with such an ID is answered with
  200 and discarded, so that no phone repeats it forever, and so is one without
  coordinates while the tracker has no last location to repeat. Keys are masked in the
  protocol log and in forwarded raw data. Each member has one current key:
  another phone, the simulation, a retirement or a new person ends it.
- **Phones.** The app reads what it needs from `/api/game-app/config`, makes its
  phone ready and reports failed permissions. Operators see per member whether the
  phone is ready, incomplete, lost or was never ready, with hints about Wi-Fi, data
  saving, activity and a low battery that keep nobody from being ready, and can simulate members
  whose phone has sent nothing for 10 minutes. `TRACCAR_GAME_POSITION_URL`
  (`game.positionUrl`) is the public address of the OsmAnd port that the app gets.
- **Game actions.** The server tracks catches, speedhunts, requests, and break
  and fake-ping jokers. When break or fake-ping jokers are in use, hunters must
  see players and supporters through mirrors. Spectators can see real trackers.
- **Speedhunt pings.** They go to the hunters only, live or static, real or
  faked: a ping to anybody else would show whom a speedhunt targets.
- **Ping log.** Every location the server writes to a mirror is logged with the
  receiving group, the path, the time of the location, and whose fake it was.
  Players and supporters read their own history of it, with a page of pings and
  a track for the replay: timetable pings, manual and live pings, live pings
  outside the playing field, and penalties. A list of allowed paths in
  `GameSentPositions` decides what they see; every other path, speedhunt pings
  above all, leaves no trace in an answer or a notification. Hunters are not
  told that their positions were sent.
- **Hunter positions jokers.** Two untimed jokers send every active hunter's
  latest position once: one to its holder only, the group hunter ping to its
  holder and the others of the holder's group, or of both participant groups
  (session setting `group_hunter_ping_recipients`). Caught people get nothing;
  a joker is used only if at least one position reached someone. Everyone the
  group hunter ping reached, except its holder, gets an alert with a push that
  names the holder.
- **Joker durations.** Break and hunter proximity jokers get their duration
  when they are granted, prefilled from the session's default; a participant can
  hold jokers of the same type with different durations, and a break lasts its
  own joker's duration. An operator can stop a running break and change the
  length of a planned or running break or a running hunter proximity joker
  (counted from its start); the joker accounting stays as it is.
- **Hunter proximity joker.** Players and supporters can use it, by request or
  through an operator. While it is on, the controlling Tool alerts its holder
  (in-app and push) when hunters come within the session's alert radius,
  without saying who or where. It uses the last known locations, and the Game
  page says when the result may be wrong because one is old. The server starts it now and ends it at its
  deadline, when its holder is caught or retired, or when an operator stops it.
  Its holder, operators and spectators see it; hunters never do.
- **Transport and buildings.** Players and supporters record rides (public
  transport, taxi, hitchhiking) and building visits; operators correct them. The
  server counts them against per-person limits (rides, stations, or minutes of
  running game, extended by limit jokers), sends reminders, and on an exceeded
  limit starts a penalty, a live upload to hunters that breaks withhold only if
  configured, or leaves it for an operator to decide. The Tool warns about
  unregistered rides from the tracker's activity.
- **Playing fields.** A session uses geofences as playing fields, each of which
  applies to some groups and can be visible to others. A field is hidden, shown
  (announced on the map, not yet in force) or active, and changes by hand or at
  a planned time, also while the game is stopped or no Tool is connected.
  Members see a geofence only while it is shown or active for them, and the
  server checks a tracker only against its session's active field. An activated
  field replaces the one its groups had. While the game runs, those concerned
  get a push about every change and a reminder 15 minutes before a field
  applies. Geofences are drawn or uploaded (KML) in the web app and exported
  there; one that is in use or planned can be edited only by the controlling
  Tool while a Tool has control.
- **Game reset.** The controlling Tool can reset a stopped game to play the same
  session again: catches, speedhunts, breaks, requests, rides and building
  visits with their penalties, used jokers, the ping log, and the notification
  history are deleted, while granted jokers, the timetable, the playing fields with their
  times, and the log stay. No tracker or mirror has a last location afterwards
  until it sends again, and their positions and events from before the reset are
  deleted: a request works for a few seconds and answers 202 with the devices
  that are left; repeat it with the same `resetId` until 200. What was recorded
  since the second of the reset and arrives after it stays. A location from before
  it is discarded, whether the phone sends it later or the server was still storing
  it (`GameResetHandler`). Devices that another session uses too are left alone
  (`GameResetService`).
- **Session log.** One log per session holds the controlling Tool's entries and
  the server's own events: game state, Silenthunt-Pings, timetable edits, live
  tracking, relays, breaks, requests, jokers, speedhunts, catches, rides and
  building visits, playing fields, control changes, settings and member changes,
  and pushes that failed. Each server event is written with the change it
  reports, so the log has it whatever caused it. Only administrators read it; it
  holds no passwords and no account addresses.
- **Language of texts for members.** Every game alert and push exists in English and German.
  The push, the banner and the history use the language the app shows: German, or
  English for every other language. The language stored with the account or the
  server wins; without one, the phone app reports the language it shows with its
  push token, so an account's phones can differ. The answers in a member's request
  list and the reasons for a refused request follow the same rule. Texts for
  members are written in both languages side by side (`GameText` here,
  `AlertText` in the Tool); errors that only operators read stay English.
- **Alerts and proximity.** The server archives game alerts by audience and
  queues native pushes. A phone whose open app already shows an alert gets no
  push of it; for that, a push waits 3 seconds while an app or browser of the
  account is connected. Several accounts get their pushes at the same time, one
  account's go out in order. Proximity can temporarily grant players and
  supporters read access to nearby peers' trackers and show anonymous location
  circles to hunters and spectators. The Tool also publishes each proximity
  episode's phase and deadline and each participant's monitoring state (outside
  the playing field, stale or missing GPS) under short leases. A participant
  whose location has not arrived for a while can get a push about it. The server
  itself tells people with a push about jokers an operator grants them, and all
  hunters about new speedhunt jokers in their pool.
- **People and invitations.** Those who play have a permanent account. It is created
  only by an invitation of an operator: one code for a set number of people, valid
  for 7 days, while Traccar's public registration must be off. A person is a Traccar
  user without rights and never an administrator, with one name for signing in and
  for display. Name, password, blocking and deletion go through `/api/game-people`;
  Traccar's own user and password endpoints refuse them. For a new password the
  operator gives out a code (24 hours). A new password and blocking end all sign-ins
  of the person at once: HTTP sessions, tokens and WebSockets (`GameSignIns`).
  Sign-ins of administrators work as in Traccar, except that a disabled account
  gets no session or WebSocket at all.
- **Phones for pushes.** The page registers its phone by changing the user
  (`notificationTokens`) and reports the language. The phone app does both with
  `POST /api/game-app/push` while it has no page, for example in a pocket, when
  Firebase gives it another push token (`GamePushPhones`). Two phones that register at
  once both stay, and open pages take over the change. A page that read the user just
  before and writes it just after can still take the new phone out again; the app's
  next page registers it again. When a push service no longer knows a token, the
  notificators take only that one out of the account as it is then, so a phone that has
  just got another token keeps it.
- **Push service.** Game pushes go through the notificator in `game.notificator`:
  `traccar` (default, the push relay of Traccar's own apps) or `firebase` (the
  Firebase project of an own phone app). To switch to Firebase, add `firebase` to
  `TRACCAR_NOTIFICATOR_TYPES`, set `TRACCAR_GAME_NOTIFICATOR=firebase`, supply the
  project's service account key (the JSON on one line) as the deployment secret
  `TRACCAR_NOTIFICATOR_FIREBASE_SERVICE_ACCOUNT`, never in the repository, and
  restart the server. All phones use the one service: a push token belongs to the
  Firebase project of its app, so phones with another app get no game pushes. If the
  notificator is missing or its settings are wrong, the pushes fail with a warning
  in the server log and an entry in the session log.
- **Drawings.** A drawing belongs to the session its owner played in when making
  it, and members see it only while that session is open, so the next game starts
  with a clean map. Whether players, supporters and hunters draw, and share within
  their role, is a setting of the session. Spectators have read-only access to their session's drawings.

## Web app

- **Name and logo.** The product is called `Fang mi wet chasch`, below an icon
  `FMWC`. The server attributes `title`, `description`, `logo`, `logoInverted` and
  `colorPrimary` replace the defaults; an own `title` is also the name below the
  icon (`OverrideTextFilter`).
- **No game.** Accounts other than administrators see the map and the game only
  while a session they belong to is open. Otherwise a page says so and names the
  session that ended last; it changes by itself when a session opens or closes.
- **Invitations.** `/invite#<code>` creates an account or sets a new password, and
  signs in. The code stays in the part of the address that browsers do not send.
  On a phone outside the app, the page first offers to open the invitation in the
  app (`ch.fangmiwetchasch.app://invite#<code>`), and to install the app if the
  server has its address: attributes `appUrlIos` and `appUrlAndroid`. Going on in
  the browser is the smaller choice.
- **Message to the phone app.** The page sends `game` when what
  `/api/game-app/config` answers may have changed: after signing in, for another
  session, phase, member, name or group, and when the server announces a change
  that the game status does not show, such as another phone that took over. One
  message per change, none for the course of the game.
- **Sign-in.** People sign in with their name. An unreachable server is not shown
  as a wrong password, a sign-in that ended leads to the login page, and signing
  out removes the phone's push token first. Drawings are always on for members.
- The **Game** page shows role-specific status, requests, jokers, and
  Silenthunt-Pings (what the timetable sends; the name is the same in every
  language). Game alerts appear in a banner and a history drawer.
- The game status carries what the Game page's **Now** panel shows: players and
  supporters get their own live pings and the audiences they reach, the hunter
  positions they receive, live pings shared with their role, their proximity
  episodes and countdowns, whether a circle shows them, and their monitoring
  state. Spectators get all of it for every participant; the hunters' view is
  unchanged. A speedhunt's target looks the same as everyone else.
- Players and supporters enter and leave rides and buildings on the Game page and
  correct stations; spectators see everyone's entries. Taps made without a
  connection wait in the browser and are sent with their original time.
- Role and number badges identify participants on the map and in the device list.
  Device Setup writes the marker attributes, including the session ID used by
  the live map to hide caught participants and a member's own outgoing mirrors.
  Run Device Setup to add session markers to trackers set up before they existed.
- Multi-participant replay plays tracks from selected devices or groups on a
  shared timeline, with optional routes and points.

See the [OpenAPI contract](openapi.yaml) for endpoint and payload details and
[development instructions](AGENTS.md) for local setup, verification, and deployment.
