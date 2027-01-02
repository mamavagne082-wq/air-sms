# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.8.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.8.0`)

- **অ্যাটমিক Friend Request, Confirm ও পারসিস্টেন্ট স্টেট ফিক্স:**
  - `Add Friend` ট্যাপ করার পর আর অকারণে `Requested` -> `Add Friend` রিভার্ট হবে না; `friend_requests` ও `sent_requests` একক Firestore `WriteBatch`-এ সেভ হয় এবং কোনো হার্ড এরর হলে সরাসরি সুনির্দিষ্ট Firebase এরর কারণ দেখায়।
  - `Confirm` বা `Delete` করার পর অ্যাটমিক `WriteBatch` দিয়ে `friends` সেভ এবং উভয় পাশের `friend_requests` ও `sent_requests` মুছে ফেলা হয় ও লোকাল ডিডুপ্লিকেশন ফিল্টারে কনফার্ম করা রিকোয়েস্ট আর কখনো ফিরে আসে না।
- **Free Fire-স্টাইল ১০-ডিজিট Sequential UID ও অটো মাইগ্রেশন (`v4.8.0`):**
  - Owner (`@alaminislam3829`) অ্যাকাউন্ট স্থায়ীভাবে **`0000000001`** লক করা, `0000000002`–`0000000050` অফিসিয়াল স্টাফের জন্য সংরক্ষিত এবং নতুন সাইন-আপে `system/counters.lastUserId` অ্যাটমিক ট্রানজ্যাকশন দিয়ে `0000000051+` আইডি তৈরি হয়।
  - Owner অ্যাপ চালু করলেই `system/counters.migrationV1Done` (`Source.SERVER`) চেক করে পুরোনো ৬-ডিজিট ইউজারদের ক্রমানুসারে `0000000051+` আইডিতে অটো-মাইগ্রেট করে, সাথে `Admin Dashboard`-এ **`Migrate All User IDs (10-Digit)`** বাটন ও `Contact info`, `UserProfileActivity`, `Friends`, `Chats`-এ লাইভ ১০-ডিজিট `displayId` ক্যাশ সিঙ্ক যুক্ত করা হয়েছে।
- **ক্রস-নেটওয়ার্ক WebRTC + Cloudflare TURN কলিং ফিক্স:** Wi-Fi <-> Mobile Data (Robi/Banglalink/GP) কলিংয়ে ডিরেক্ট রিয়েল-টাইম Firestore সিগনালিং (`calls/{callId}` + ICE candidate কিউয়িং), R8 keep-rules, Android 12+ `setCommunicationDevice` অডিও রাউটিং এবং লাইভ অন-স্ক্রিন `TURN: OK • ICE` ডায়াগনস্টিক।
- **অথেনটিক Discord + Messenger/WhatsApp প্রোফাইল কার্ড (`UserProfileActivity`):** ব্যানার হেডার, লাইভ সবুজ/ধূসর স্ট্যাটাস ডট, লাইভ `Friends / Followers / Following` কাউন্টার, `Mutual Friends • Mutual Servers`, `Main` (`Bio`, `Member Since`, `Friends Since`, `Private Note`) এবং `Activity` ট্যাব।
- **Discord-স্টাইল `Invite a friend` বটম শীট:** প্রতিটি Server, Channel, Group ও Voice Room-এ `Share Invite`, `Copy Link`, `QR Code`, `Messages`, `Email` টাইলস ও লাইভ সার্চসহ সরাসরি বন্ধু ইনভাইট করার শীট।
- **পুনরুদ্ধারকৃত `Anonymous` মোড ও `All Settings` শর্টকাট:** Community ট্যাবের নিচে মিনি প্রোফাইল বার, `🎭 Anonymous` এবং `⚙ All Settings` শর্টকাট।
- **ফুল-স্ক্রিন Discord ভয়েস রুম ও ক্রিয়েটর কন্ট্রোল:** `VoiceRoomActivity` + `RECORD_AUDIO` পারমিশন, Category/Channel তৈরি-রিনেম-ডিলিট ও `amairsms://join/...` ডিপ-লিংক।

---

## 📥 Download Dual ABI APKs (`v4.8.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.8.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
