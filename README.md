# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.3.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.3.0`)

- **ইনস্ট্যান্ট রিয়েল-টাইম সোশ্যাল ও মেসেজ সিঙ্ক (Zero Delay):** `Add Friend`, `Follow`, `Confirm`, `Delete`, এবং `Follow Back` ট্যাপ করলেই **Optimistic UI**-এর মাধ্যমে সাথে সাথে স্ক্রিনে আপডেট হয় এবং Firebase Firestore সাব-কালেকশন (`friend_requests`, `followers`, `friends`, `message_requests`) ও লাইভ `addSnapshotListener` + FCM দিয়ে দুই ফোনে রিয়েল-টাইমে সিঙ্ক হয়।
- **নতুন Facebook + Instagram + Messenger স্টাইল Requests ট্যাব:** উপরে ফিল্টার চিপ (`All | Requests | Followers | Friends | Messages`), এবং ৫টি সেকশন: **Friend Requests** (`Confirm` / `Delete`), **New Followers** (`Follow Back` / `Following`), **Message Requests** (`Accept` / `Delete` / `Block`), **Suggested for you** (বিদ্যমান ফ্রেন্ড বাদ দিয়ে শুধু নতুন ইউজার), ও **Your Friends** (`Message` / `Call` / `Unfriend`)।
- **প্রাইভেসি সেটিংস (`Who can send me requests?`):** `Settings -> Privacy` থেকে রিকোয়েস্ট গ্রহণ নিয়ন্ত্রণ (`Everyone`, `Followers only`, `No one`) করা যায়।
- **ইনস্ট্যান্ট অপ্টিমিস্টিক ফটো ও ভয়েস মেসেজ:** গ্যালারি/ক্যামেরা থেকে ছবি বা ভয়েস পাঠালেই ব্যাকগ্রাউন্ডে ১০৮০px (৭৫% WebP) কম্প্রেশন ও আপলোডের আগেই তাৎক্ষণিক চ্যাট বাবল (`Sending…` -> `✓` -> `✓✓`) দেখা যায়।
- **আসল Discord ২-কলাম কমিউনিটি হাব:** বাঁ পাশে **Server Rail (`#1E1F22`)** ও ডান পাশে **Channel Tree / Messages (`#2B2D31`)**, **Cloudflare TURN WebRTC Voice Room**, Server/Channel/Group ক্রিয়েশন ও মডারেশন।
- **Zero Startup Popups & ১০০% Bluetooth-মুক্ত:** অ্যাপ ওপেন করলে অনলাইনে কোনো Bluetooth, Wi-Fi, Hotspot বা Location পপআপ আসে না; কেবল ইন্টারনেট না থাকলে Quick Share স্টাইল `Enable Offline Mode` শীট দেখায়।
- **আল্ট্রা-লো-ল্যাটেন্সি WebRTC + Cloudflare TURN (`turn.cloudflare.com`):** ৩০–৬০ ms লো-ল্যাটেন্সি **Opus (48 kHz, FEC, DTX অফ)** ভয়েস ও নেটওয়ার্ক-অ্যাডাপ্টিভ **HD ভিডিও কল**, Paid Verified (`1M / 1Y / Lifetime / Manual`), 3-Tier RBAC Owner (`@alaminislam3829` | `985487`), ও Google Drive প্রাইভেট `appDataFolder` ব্যাকআপ।

---

## 📥 Download Dual ABI APKs (`v4.3.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.3.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
