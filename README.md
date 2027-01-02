# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.14.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.14.0`)

- **পরিচ্ছন্ন WhatsApp/Messenger-স্টাইল কল স্ক্রিন ও তাৎক্ষণিক বাই-ডাইরেকশনাল কলিং (`v4.14.0`):**
  - কল স্ক্রিন থেকে সব টেকনিক্যাল ডিবাগ ব্যাজ (`TURN: OK`, `ICE: ...`, `ID`) সম্পূর্ণ সরিয়ে কেবল পরিচ্ছন্ন **`Calling…` → `Ringing…` → `Connecting…` → `00:01` লাইভ টাইমার** রাখা হয়েছে।
  - কোনো কনটেনশন বা রেস ছাড়াই স্ট্যান্ডার্ড `calls/{callId}` সিগনালিং (`status = "calling"` → `"ringing"` → `"answered"`, `offerSdp`/`offerType`, `answerSdp`/`answerType`), `callerUid`/`calleeUid` + `calleeKey` ইনকামিং লিসেনার ও সিঙ্ক্রোনাইজড `pendingRemoteOfferSdp` অটো-অ্যানসার ফিক্স করা হয়েছে যাতে যেকোনো ইউজার যেকোনো ইউজারকে সাথে সাথে কল করতে ও ধরতে পারেন।
- **সর্বজনীন বাই-ডাইরেকশনাল WebRTC কলিং ও ব্যাকগ্রাউন্ড/লক-স্ক্রিন রিংগিং (`v4.13.0`):**
  - যেকোনো ইউজার যেকোনো ইউজারকে Wi-Fi <-> Mobile Data বা Mobile Data <-> Mobile Data-তে অডিও/ভিডিও কল দিলে `CloudflareTurnProvider`-এ TCP/TLS (`443` / `5349` / `3478`) TURN রুট অগ্রাধিকার পায় এবং **`ICE: Checking`-এ ৪ সেকেন্ডের বেশি আটকে থাকলে স্বয়ংক্রিয়ভাবে `IceTransportsType.RELAY` + `restartIce()`** ট্রিগার হয়ে ১–৩ সেকেন্ডে `Connected (00:00)` অবস্থায় চলে আসে।
  - মনোটোনিক `calls/{callId}` সিগনালিং স্ট্যাটাস (`ringing` → `accepted` → `answered` → `ended`/`declined`), `pc.remoteDescription == null` ডুপ্লিকেট গার্ড, `onSetSuccess()`-এর ভেতর ICE ক্যান্ডিডেট ফ্লাশিং এবং `MODE_IN_COMMUNICATION` অডিও ফোকাস যুক্ত হয়েছে।
  - অ্যাপ মিনিমাইজ, বন্ধ বা ফোন লক থাকলেও **Always-On ব্যাকগ্রাউন্ড `RelayService` + `FOREGROUND_SERVICE_PHONE_CALL` + `CallStyle` হাই-প্রায়োরিটি ফুল-স্ক্রিন ওয়েকআপ (`Answer` / `Decline`)** দিয়ে সাথে সাথে স্ক্রিন জ্বলে উঠে রিং হবে।
- **আসল Display Name ও সঠিক Avatar Initial ফিক্স (`v4.12.0`):**
  - Chats লিস্ট, Stories সারি, চ্যাট হেডার, Calls এবং Friends/Requests-এ এখন কঠোর অগ্রাধিকার মেনে নাম দেখানো হয়: **১) কাস্টম Nickname → ২) Firestore-এর আসল `displayName` → ৩) `@` ছাড়া পরিচ্ছন্ন fallback** — কখনোই প্রোফাইলের আসল নামের জায়গায় `@username` ওভাররাইট হবে না এবং যাদের নাম অসম্পূর্ণ ছিল তা পেছন থেকে স্বয়ংক্রিয়ভাবে Firestore `users/{peer}` থেকে সিঙ্ক হবে।
  - সকল গোলাকার লেটার অ্যাভাটার থেকে `@` অক্ষর বাদ দিয়ে নামের প্রথম প্রকৃত অক্ষর দেখানো হয়েছে (`DisplayNameUtils.avatarInitial`)।
- **হালকা অনলাইন Voice-to-Text (`SpeechRecognizer`) ডিক্টেশন (`v4.12.0`):**
  - কোনোরকম ভারী অফলাইন মডেল বা `.so` লাইব্রেরি ছাড়াই APK সাইজ অক্ষুণ্ণ রেখে **Chats** ও **Community** উভয় কম্পোজারে আলাদা **Voice-to-Text (`ic_dictate`)** বাটন যুক্ত করা হয়েছে।
  - অ্যান্ড্রয়েডের নিজস্ব `SpeechRecognizer`-এর `EXTRA_PARTIAL_RESULTS` দিয়ে কথা বলার সাথে সাথে লাইভ টেক্সট বক্সে লেখা উঠবে; ডিফল্ট ভাষা **বাংলা (`bn-BD`)** এবং এক ট্যাপে **English (`en-US`)** ও **System Default**-এ বদলানো যাবে।
- **সব ইউজারের জন্য সিমেট্রিক অডিও ও ভিডিও WebRTC কলিং ফিক্স (`v4.11.0`):**
  - Owner বা সাধারণ ইউজার—যেকোনো দিক থেকেই কল দিলে `calls/{callId}` ডকুমেন্টে উভয়ের প্রকৃত Firebase Auth UID (`callerUid`, `calleeUid`), স্ট্যান্ডার্ড `{ type, sdp }` offer/answer, এবং `callerCandidates` / `calleeCandidates` দিয়ে সমানভাবে সিগনালিং সম্পন্ন হয় ও `calleeUid` + `calleeKey` দুইভাবেই ইনকামিং কল লিসেনার কাজ করে।
  - `pc.remoteDescription == null` থাকা অবস্থায় আসা সব ICE ক্যান্ডিডেট `pendingRemoteCandidates` কিউতে জমা হয়ে `setRemoteDescription().onSetSuccess()`-এর ভেতর ফ্লাশ হয়; Cloudflare TURN রুট একক IceServer গ্রুপে ও `GATHER_ONCE` মোডে চালানোয় `ICE: Gathering` / `Connecting...` ডেডলক দূর হয়েছে।
  - ভিডিও কলে `SurfaceViewRenderer` সিঙ্ক্রোনাস ইনিশিয়ালাইজেশন ও `m=video` অফারে `createAnswer()`-এর আগেই লোকাল/রিমোট ভিডিও ট্র্যাক `addSink(svrRemoteVideo)` যুক্ত হওয়ায় রিমোট ভিডিও কালো হয়ে থাকবে না এবং কানেক্ট হতেই সরাসরি `00:00` টাইমারে চলে যাবে।
- **Wi-Fi <-> Mobile Data ও Mobile Data <-> Mobile Data ইনস্ট্যান্ট কলিং (`v4.10.0`):**
  - উভয় ফোনে `ICE: Starting`-এ আটকে থাকা বন্ধ করতে Firestore `calls/{callId}` লিসেনার শুরু করার আগে Firebase Auth সেশন নিশ্চিত করা হয়েছে, এবং সরাসরি `Source.SERVER` Offer/Answer/ICE রিকভারি পোলিং + স্ট্যান্ডার্ড Opus SDP (স্বয়ংক্রিয় raw fallback সহ) যুক্ত করা হয়েছে।
  - `CloudflareTurnProvider`-এ STUN ও `turn.cloudflare.com:443/80/5349/3478` TURN/TURNS রুট আলাদাভাবে কনফিগার করায় Robi/Banglalink/GP মোবাইল ডাটা CGNAT-এর ভেতর দিয়েও কানেক্ট হয়।
  - কল দেওয়ার সাথে সাথে তাৎক্ষণিক `CALL_INVITE` ও সরাসরি Firestore ইনকামিং কল লিসেনার + `airhybrid_calls_v2` হাই-প্রায়োরিটি ফুল-স্ক্রিন ওয়েকআপ নোটিফিকেশনের মাধ্যমে WhatsApp/Messenger-এর মতো `< ১ সেকেন্ডে` রিং শুরু হয় ও ৬০ সেকেন্ড পর্যন্ত স্থায়ী থাকে।
- **WhatsApp/Messenger-এর মতো স্থির Chat List অর্ডারিং (`v4.9.0`):**
  - চ্যাট লিস্ট এখন কেবল প্রকৃত `lastMessageTime` (নতুন মেসেজ বা কল লগ) ও `isPinned` অনুসারে সাজানো হয় — কোনো ইউজার অনলাইন এলে, `lastSeen` বদলালে বা প্রোফাইল/রিড রিসিপ্ট আপডেট হলে চ্যাট একা একা আর উপরে-নিচে লাফাবে না।
  - Firestore `FieldValue.serverTimestamp()` + ক্লক-স্কিউ ক্ল্যাম্পিং এবং `DiffUtil` পার্শিয়াল পে-লোড আপডেটের ফলে অনলাইন ডট/টিক বদলালেও কোনো ফ্লিকার বা পজিশন জাম্প হবে না। দীর্ঘক্ষণ চেপে ধরে `Pin chat` / `Unpin chat` করা যাবে।
- **অ্যাটমিক Friend Request, Confirm ও পারসিস্টেন্ট স্টেট ফিক্স:**
  - `Add Friend` ট্যাপ করার পর আর অকারণে `Requested` -> `Add Friend` রিভার্ট হবে না; `friend_requests` ও `sent_requests` একক Firestore `WriteBatch`-এ সেভ হয় এবং কোনো হার্ড এরর হলে সরাসরি সুনির্দিষ্ট Firebase এরর কারণ দেখায়।
  - `Confirm` বা `Delete` করার পর অ্যাটমিক `WriteBatch` দিয়ে `friends` সেভ এবং উভয় পাশের `friend_requests` ও `sent_requests` মুছে ফেলা হয় ও লোকাল ডিডুপ্লিকেশন ফিল্টারে কনফার্ম করা রিকোয়েস্ট আর কখনো ফিরে আসে না।
- **Free Fire-স্টাইল ১০-ডিজিট Sequential UID ও অটো মাইগ্রেশন:**
  - Owner (`@alaminislam3829`) অ্যাকাউন্ট স্থায়ীভাবে **`0000000001`** লক করা, `0000000002`–`0000000050` সংরক্ষিত এবং নতুন সাইন-আপে `system/counters.lastUserId` অ্যাটমিক ট্রানজ্যাকশন দিয়ে `0000000051+` আইডি তৈরি হয়।
  - Owner অ্যাপ চালু করলেই `system/counters.migrationV1Done` (`Source.SERVER`) চেক করে পুরোনো ৬-ডিজিট ইউজারদের `0000000051+` আইডিতে অটো-মাইগ্রেট করে, সাথে `Admin Dashboard`-এ **`Migrate All User IDs (10-Digit)`** বাটন ও `Contact info`, `UserProfileActivity`, `Friends`, `Chats`-এ লাইভ ১০-ডিজিট `displayId` ক্যাশ সিঙ্ক যুক্ত করা হয়েছে।
- **ক্রস-নেটওয়ার্ক WebRTC + Cloudflare TURN কলিং ফিক্স:** Wi-Fi <-> Mobile Data (Robi/Banglalink/GP) কলিংয়ে ডিরেক্ট রিয়েল-টাইম Firestore সিগনালিং (`calls/{callId}` + ICE candidate কিউয়িং), R8 keep-rules, Android 12+ `setCommunicationDevice` অডিও রাউটিং এবং লাইভ অন-স্ক্রিন `TURN: OK • ICE` ডায়াগনস্টিক।
- **অথেনটিক Discord + Messenger/WhatsApp প্রোফাইল, `Invite a friend` শীট, `Anonymous` ও ফুল-স্ক্রিন Voice Rooms:** সম্পূর্ণ বৈশিষ্ট্যসহ সংরক্ষিত।

---

## 📥 Download Dual ABI APKs (`v4.14.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.14.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

- **নতুন 64-bit ফোন (Android 10–15):** [`app-arm64-v8a-release.apk`](https://github.com/mamavagne082-wq/air-sms/releases/latest/download/app-arm64-v8a-release.apk)
- **পুরোনো 32-bit ফোন (Android 7/8/9):** [`app-armeabi-v7a-release.apk`](https://github.com/mamavagne082-wq/air-sms/releases/latest/download/app-armeabi-v7a-release.apk)

---

## 📶 Bluetooth-মুক্ত অফলাইন Wi-Fi Mesh কীভাবে কাজ করে?

- অ্যাপটি ডিফল্টভাবে সম্পূর্ণ **Online Mode**-এ চলে (কোনো Bluetooth পারমিশন নেই, ব্যাকগ্রাউন্ডে শূন্য রেডিও কনফ্লিক্ট)।
- কেবল ইন্টারনেট না থাকলে `Enable Offline Mode` ট্যাপ করে Wi-Fi ও Location চালু করলে **Wi-Fi Direct + NSD LAN Mesh** এর মাধ্যমে কাছের ডিভাইসে বা ইন্টারনেট-যুক্ত Bridge Node হয়ে Firebase-এ মেসেজ পৌঁছে যায়।

---

## 🔒 নিরাপত্তা ও গোপনীয়তা

- সকল প্রাইভেট মেসেজ প্রেরকের ফোনে **AES-256-GCM** দিয়ে এনক্রিপ্ট হয়ে তারপর নেটওয়ার্কে যায়; কেবল `@username` ও `ID` প্রদর্শিত হয়।
- **Anti-Tamper (`SecurityGuard`)** এবং R8 অবফাস্কেশন অফিসিয়াল সাইনিং ছাড়া রিপ্যাকেজিং প্রতিরোধ করে।
