# Relay: Simple Design System and Stitch Prompt

Working name: **Relay**, a 1:1 and group messaging app for Nigerian mobile numbers (+234) only.

## 1. Principles

- **Calm:** lots of white space, one muted accent colour, soft corners, no decoration for its own sake.
- **Familiar:** patterns people already know from messaging apps, without copying anyone's brand.
- **Mobile first:** design at 390 x 844.
- **Every screen has its states:** loading, empty, error, and offline.

## 2. Tokens

### Colour

| Token | Hex | Use |
|---|---|---|
| `primary` | #327A5A | Buttons, links, outgoing bubbles, unread badge |
| `primary-pressed` | #2A684C | Pressed state |
| `primary-soft` | #EAF3EE | Empty-state icon background, selected rows, chats with unread messages |
| `bg` | #FCFDFC | Screen background |
| `surface` | #F2F6F4 | Input fill, incoming bubbles, cards |
| `border` | #E6ECE9 | Dividers, input borders |
| `text` | #26322C | Headings and body |
| `text-muted` | #616E67 | Secondary text, timestamps, previews |
| `error` | #BE4B42 | Errors, failed sends, destructive actions |
| `success` | #5DB592 | Online dot, read ticks |
| `warning` | #8F5C10 | Offline and connecting banner |

Dark mode is optional. If it is included, it covers Chats and Conversation only.

### Typography (Inter)

| Style | Size / line height | Weight |
|---|---|---|
| Title | 28 / 34 | 600 |
| Section | 20 / 26 | 600 |
| Body | 16 / 24 | 400 |
| Label | 14 / 20 | 500 |
| Meta | 12 / 16 | 400 |

### Spacing, shape, and motion

- **Spacing:** 4px grid. Use 4, 8, 12, 16, 24, 32, 48. Screen side margin is 16.
- **Radius:** full for buttons, avatars and chips, 18 for inputs, 24 for cards and chat rows, 22 for bubbles.
- **Elevation:** none, except the floating button and bottom sheets: `0 4 16 rgba(16,24,40,0.12)`.
- **Icons:** outline style, 24px, 2px stroke.
- **Touch target:** 48px minimum.
- **Motion:** soft and unhurried, on the curve `cubic-bezier(0.3, 0, 0.1, 1)`: 200ms for colour, 320ms for fades and tabs, 420ms for screens.
  - A pushed screen glides in from the right while the one below drifts left 20% and dims. Back reverses it.
  - Tabs cross-fade with a small slide towards the chosen one. The tab bar stays still.
  - Every tappable thing squeezes softly while pressed (rows and buttons to 97%, icon buttons to 86%).
  - Skeleton shimmer runs 1.1s.

## 3. Components

| Component | Spec |
|---|---|
| **Button, primary** | 52px tall, full width, pill shaped, `primary` fill, white label 16/600. Disabled: 40% opacity. |
| **Button, outline** | 52px, pill shaped, 1px `border` outline, `primary` label. |
| **Text link** | `primary`, 14/500. |
| **Input** | 52px, `surface` fill, 1.5px `border` outline. Focus: `primary` at 60%. Error: `error` outline plus red helper text. |
| **Phone input** | Fixed "+234" prefix box on the left (no country picker), number field on the right. |
| **OTP input** | Six 48 x 56 boxes, 8px gap. Filled boxes get a `primary` border. Wrong code turns all six `error`. |
| **Avatar** | Circle, sizes 40 / 56 / 96. Initials on `primary-soft` when there is no photo. |
| **Chat row** | 72px tall. Avatar, name (16/600), preview (14 muted, one line), time (12 muted). No dividers. |
| **Chat row, unread** | `primary-soft` card behind the row, name 700, preview in `text`, time in `primary`, and a badge with the number missed ("99+" at most). |
| **Unread line** | In a conversation, above the first message missed: "3 unread messages" in a `primary-soft` pill between two hairlines. Goes away when the user replies. |
| **Message bubble** | Max 78% width, 22 radius, 8 radius on the tail corner. Outgoing: `primary` with white text. Incoming: `surface` with `text`. Time and ticks at 12 muted. |
| **Composer** | Bottom bar, attachment icon, pill text field "Message", 44px round `primary` send button. |
| **Top bar** | 56px. Back arrow or title. Right-side action icons. |
| **Bottom tab bar** | Three tabs: Chats, Contacts, Settings. Active tab uses `primary`. Chats carries a badge with all unread messages. |
| **Empty state** | Centred 64px icon in a `primary-soft` circle, title (Section), one line of body (Body, muted), optional primary button. |
| **Skeleton** | `surface` blocks with shimmer, same shape and size as the real content. |
| **Banner** | Full width, 40px. `warning` for connecting or offline, `error` for failures. |
| **Toast** | Dark `text` background, white label, bottom, auto-dismiss after 3s. |
| **Bottom sheet** | White, 16 top radius, drag handle. Used for attachments and message actions. |
| **Call button** | Outline phone icon in the top bar's right-side actions, 24px, 48px touch target. Shown only in one-to-one chats. |
| **Call controls** | A row of round icon buttons, 64px, with a 48px minimum: mute, end call, and speaker. With a headset, the third button is Audio output and opens a list. End call uses `error`. Answer (`primary`) and Decline (`error`) are the primary button shape, side by side. |

## 4. Screens (MVP)

| # | Screen | Purpose | States |
|---|---|---|---|
| 1 | Splash | Logo while the app loads | Loading |
| 2 | Welcome | Start registration or log in | Default |
| 3 | Register: phone | Enter a Nigerian number | Default, typing, invalid, sending |
| 4 | Verify code | Enter the 6-digit OTP | Default, filled, wrong code, verifying, resend timer |
| 5 | Profile setup | Name and optional photo | Default, saving, name required |
| 6 | Chats | Conversation list | Loading (skeleton), empty, populated, offline banner |
| 7 | Contacts | Find people on Relay, invite the rest | Loading, empty, no permission, no search results |
| 8 | Conversation | Send and read messages | Loading older messages, empty thread, typing indicator, send failed, offline |
| 9 | Settings | Profile, delete account | Default |
| 10 | Error, full screen | Load failure with retry | Error |
| 11 | Calling | Outgoing voice call: avatar, name, status line, mute, end, speaker | Calling..., Ringing..., Connecting..., On hold (with Resume), ended with a reason (No answer, On another call, Declined, Can't reach Relay. Check your connection., Couldn't connect. Try again.), Microphone refused (a dialog with Open settings before the call starts) |
| 12 | Incoming call | Answer or decline a call, full screen over the lock screen when locked. Never opens chats | Status line "Relay voice call" while it rings, system microphone prompt, Connecting..., Microphone refused ("Relay needs the microphone for calls. Allow it in settings." with Open settings, ends as "Call declined"), Call ended. No missed-call text here: the chat gets "Missed voice call" |
| 13 | In call | Talk, with a timer and "Encrypted end to end" under the status line. Leaving keeps the call going | Connecting..., timer, Reconnecting..., On hold (in place of the status or timer, with a Resume button above the controls), Call ended, Call ended. The connection was lost., Couldn't use the microphone. Try again. Muted shows on the mute button only, not as text |

Log in reuses screens 2, 3, and 4. Screen 5 appears only for new accounts.

Screens 11 to 13 are the voice call screens. They are not in the Stitch prompt in section 7.

## 5. Flows

- **Register:** Welcome, then Phone, then Verify code, then Profile setup, then Chats (empty).
- **Log in:** Welcome ("I already have an account"), then Phone, then Verify code, then Chats.
- **Message:** Chats, then Contacts, then Conversation. Tapping a chat row opens Conversation.

## 6. Phone number rules (Nigeria only)

- Country is fixed to Nigeria, +234. There is no country picker. Currency and locale are NGN and en-NG.
- Accept either the local form, 11 digits starting with 0 (e.g. `0803 123 4567`), or `+234` followed by 10 digits.
- The UI checks format only. The server verifies the number.
- Invalid message: "Enter a valid Nigerian number, e.g. 0803 123 4567".
- Show the number as `+234 803 123 4567` once it is saved.

## 7. Stitch prompt

Paste everything between the lines into Stitch.

---

Design a mobile messaging app called Relay for users in Nigeria. iOS and Android, 390 x 844 frames, light mode. The style is clean, simple, and calm, with one green accent and lots of white space.

**Design system**
- Font: Inter. Titles 28/34 semibold, section headers 20/26 semibold, body 16/24, labels 14/20 medium, meta 12/16.
- Colours: primary #327A5A, primary pressed #2A684C, primary soft #EAF3EE, background #FCFDFC, surface #F2F6F4, border #E6ECE9, text #26322C, muted text #616E67, error #BE4B42, success #5DB592, warning #8F5C10.
- Outgoing message bubble: primary with white text. Incoming bubble: surface with dark text.
- Corner radius: 12px for buttons and inputs, 16px for cards and bubbles, fully round avatars.
- Buttons: 52px tall, full width. Inputs: 52px, 1px border, 2px green border on focus.
- 4px spacing grid. 16px screen margins. Outline icons, 24px.
- No gradients, no heavy shadows, no stock photos, no illustrations beyond a simple logo. Use initials avatars with Nigerian sample names such as Amaka, Chinedu, and Tunde.

**Screens**

1. Splash: centred logo and a small loading indicator.
2. Welcome: logo, tagline "Stay close to the people who matter", primary button "Create account", text link "I already have an account".
3. Register, phone number: heading "What's your phone number?", helper "We'll send a 6-digit code." Fixed "+234" prefix box (no country picker), input placeholder "080 1234 5678", primary button "Continue", disabled until the number is valid. Show these states: typing, invalid with red text "Enter a valid Nigerian number, e.g. 0803 123 4567", and sending with a spinner in the button.
4. Verify code: heading "Enter the code", subtext "Sent to +234 803 *** 4567". Six separate OTP boxes. Show a countdown "Resend code in 0:30", then a "Resend code" link. States: filled, wrong code (all boxes red, message "That code is incorrect"), and verifying.
5. Profile setup: circular avatar with a camera button, "Your name" input, primary button "Continue". States: saving, and name required error.
6. Chats (main tab): top bar titled "Chats" with search and new-chat icons. Rows show avatar, name, last message preview, time, and a green unread badge. Bottom tabs: Chats, Contacts, Settings. Show four states:
   - Loading: six skeleton rows with shimmer.
   - Empty: centred icon in a green circle, title "No chats yet", body "Start a conversation with someone in your contacts.", button "Find contacts".
   - Populated.
   - Offline: amber banner "Connecting…" at the top.
7. Contacts: search field. Section "On Relay" lists contacts. Section "Invite to Relay" has an SMS invite row. States: loading, empty ("No contacts on Relay yet", button "Invite friends"), no permission ("Allow contacts access to find friends", button "Allow access"), and no search results.
8. Conversation: top bar with back arrow, avatar, name, and status ("Online" or "Last seen today at 9:41 AM"). Date separator "Today". Incoming and outgoing bubbles with time and read ticks. A typing indicator bubble with three dots. Bottom composer with attachment icon, pill field "Message", and round green send button. Show these states: loading older messages (skeleton bubbles), empty thread ("Say hello" with a short line of body text), failed send (red retry icon on the bubble), and offline banner.
9. Settings: profile card with avatar, name, and "+234 803 123 4567". Rows: Account, Notifications, Privacy, Help. Red "Delete account" row at the bottom. There is no log out.
10. Error, full screen: icon, "Couldn't load your chats", a short line of body text, and a primary "Try again" button.

Navigation: bottom tabs appear on Chats, Contacts, and Settings only. Pushed screens use a back arrow in the top bar.

Deliver each screen in its states, in a consistent layout, with the tokens above applied. Add a dark-mode version of Chats and Conversation only.

---

## 8. Build notes

- Generate screens in batches: first 1 to 5 (onboarding), then 6 to 8 (messaging), then 9 and 10. Batches give cleaner results than one huge prompt.
- If Stitch drifts from the colours, repeat the hex values in the next prompt.
- Check that the phone field only accepts Nigerian formats before it goes into code.
