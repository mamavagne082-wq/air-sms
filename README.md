# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.0.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং ও কলিং অ্যাপ। এটি **Online-First (Firebase Firestore/FCM + MQTT-over-WSS + Cloudflare Realtime TURN)** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.0.0`)

- **Zero Startup Popups & ১০০% Bluetooth-মুক্ত:** অ্যাপ ওপেন করলে অনলাইনে কোনো Bluetooth, Wi-Fi, Hotspot বা Location পপআপ আসে না; Firebase + Cloudflare TURN নীরবে কাজ করে।
- **Quick Share / SHAREit স্টাইল অফলাইন প্রম্পট:** কেবল সত্যিকারের ইন্টারনেট না থাকলে (`!hasInternet`) মেসেজ `PENDING_MESH`-এ কিউ হয়ে `Enable Offline Mode` শীট দেখায়; এক ট্যাপে Wi-Fi + Location অন করা যায় এবং নেট ফিরলে অটো-হাইড হয়ে Firebase-এ সিঙ্ক হয়।
- **Wi-Fi Direct + LAN ব্রিজ রিলে (`MeshRelayManager`):** Bluetooth ছাড়াই সর্বোচ্চ ৪ হপ পর্যন্ত এনক্রিপ্টেড অফলাইন রিলে; কাছের কোনো AM Air sms ফোনে ইন্টারনেট থাকলে সেটি সাইলেন্ট Bridge Node হিসেবে Firebase Firestore-এ পৌঁছে দেয়।
- **আল্ট্রা-লো-ল্যাটেন্সি WebRTC + Cloudflare TURN (`turn.cloudflare.com`):** ৩০–৬০ ms লো-ল্যাটেন্সি **Opus (48 kHz, FEC, DTX অফ)** ভয়েস ও নেটওয়ার্ক-অ্যাডাপ্টিভ **HD ভিডিও কল**।
- **গ্লোবাল `"online"` প্রেজেন্স ও তাৎক্ষণিক ডেলিভারি (`✓✓`):** Robi / Banglalink / GP / Wi-Fi সব নেটওয়ার্কে MQTT **LWT + Retained Presence** এবং `NetworkCallback` অটো-রিকানেক্ট।
- **Facebook / Instagram-স্টাইল Blue Verified ব্যাজ (`✓`), Paid Plans ও লাইভ RBAC:** Owner (গোল্ড), Admin / Verified Subscriber (`1M / 1Y / Lifetime / Manual`), ও Moderator (টিল শিল্ড) ব্যাজ; **Trust & Safety Admin Dashboard**।
- **Anonymous Stranger Chat ও AM Air Community:** `Chats • Community • Requests • Calls` ৪-ট্যাব নেভিগেশন, ইন্টারেস্ট-ম্যাচড অ্যানোনিমাস Stranger Chat (ব্যাজহীন)।
- **E2EE ও প্রাইভেট Google Drive ব্যাকআপ (`appDataFolder`):** AES-256-GCM + ECDH (`secp256r1`); `.ambak` ও Drive এনক্রিপ্টেড চ্যাট ব্যাকআপ।
- **ডুয়াল-ABI রিলিজ APK ও ইন-অ্যাপ অটো-আপডেটার:** নতুন ৬৪-বিট (`arm64-v8a`) ও পুরোনো ৩২-বিট (`armeabi-v7a`) ফোনের জন্য আলাদা `< 20 MB` APK।

---

## 📥 Download Dual ABI APKs (`v4.0.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.0.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
