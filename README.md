# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.2.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.2.0`)

- **আসল Discord ২-কলাম কমিউনিটি হাব:** বাঁ পাশে **Server Rail (`#1E1F22`)** (উপরে Home/DM আইকন, সার্ভার আইকন, সাদা অ্যাক্টিভ ইন্ডিকেটর, আনরিড/স্পিকার ব্যাজ ও গ্রিন `+` ক্রিয়েট বাটন) এবং ডান পাশে **Channel Tree / Messages (`#2B2D31`)** (`👋 WELCOME`, `📢 ENTRANCE`, `💬 CHAT`, `🔊 VOICE ROOMS` ও লাইভ স্পিকার তালিকা)।
- **Server, Broadcast Channel ও Group Chat তৈরি (`+` বাটন):** যেকোনো ইউজার এক ট্যাপে নতুন Discord Server, Telegram-স্টাইল Broadcast Channel, বা WhatsApp/Messenger-স্টাইল Group Chat তৈরি ও Invite Code দিয়ে জয়েন করতে পারে।
- **শক্তিশালী রোল ও মডারেশন কন্ট্রোল:** সার্ভার/চ্যানেল/গ্রুপের মধ্যে Lock Chat, Kick/Ban, Admin/Moderator নিয়োগ, **Cloudflare TURN WebRTC Voice Room** + Force-Mute Mic, পিন/ডিলিট মেসেজ, চ্যানেল তৈরি/মুছা, ও Blue Verified (`✓`) ব্যাজ।
- **Zero Startup Popups & ১০০% Bluetooth-মুক্ত:** অ্যাপ ওপেন করলে অনলাইনে কোনো Bluetooth, Wi-Fi, Hotspot বা Location পপআপ আসে না; কেবল ইন্টারনেট না থাকলে Quick Share স্টাইল `Enable Offline Mode` শীট দেখায়।
- **Wi-Fi Direct + LAN ব্রিজ রিলে (`MeshRelayManager`):** Bluetooth ছাড়াই সর্বোচ্চ ৪ হপ পর্যন্ত এনক্রিপ্টেড অফলাইন রিলে; কাছের কোনো AM Air sms ফোনে ইন্টারনেট থাকলে সেটি সাইলেন্ট Bridge Node হিসেবে Firebase Firestore-এ পৌঁছে দেয়।
- **আল্ট্রা-লো-ল্যাটেন্সি WebRTC + Cloudflare TURN (`turn.cloudflare.com`):** ৩০–৬০ ms লো-ল্যাটেন্সি **Opus (48 kHz, FEC, DTX অফ)** ভয়েস ও নেটওয়ার্ক-অ্যাডাপ্টিভ **HD ভিডিও কল**।
- **Paid Verified Plans & 3-Tier Global RBAC:** Owner (`@alaminislam3829` | `985487`), Paid Verified (`1M / 1Y / Lifetime / Manual`), Google Drive প্রাইভেট `appDataFolder` ব্যাকআপ ও ইন-অ্যাপ অটো-আপডেটার।

---

## 📥 Download Dual ABI APKs (`v4.2.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.2.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
