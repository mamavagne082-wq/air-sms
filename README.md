# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.6.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.6.0`)

- **ক্রস-নেটওয়ার্ক WebRTC + Cloudflare TURN কলিং ফিক্স:** Wi-Fi <-> Mobile Data (Robi/Banglalink/GP) কলিংয়ে ডিরেক্ট রিয়েল-টাইম Firestore সিগনালিং (`calls/{callId}` + ICE candidate কিউয়িং), R8 keep-rules, Android 12+ `setCommunicationDevice` অডিও রাউটিং এবং লাইভ অন-স্ক্রিন `TURN: OK • ICE` ডায়াগনস্টিক।
- **অথেনটিক Discord + Messenger/WhatsApp প্রোফাইল কার্ড (`UserProfileActivity`):** ব্যানার হেডার, লাইভ সবুজ/ধূসর স্ট্যাটাস ডট, লাইভ `Friends / Followers / Following` কাউন্টার, `Mutual Friends • Mutual Servers`, `Main` (`Bio`, `Member Since`, `Friends Since`, `Private Note`) এবং `Activity` ট্যাব।
- **Discord-স্টাইল `Invite a friend` বটম শীট:** প্রতিটি Server, Channel, Group ও Voice Room-এ `Share Invite`, `Copy Link`, `QR Code`, `Messages`, `Email` টাইলস ও লাইভ সার্চসহ সরাসরি বন্ধু ইনভাইট করার শীট।
- **পুনরুদ্ধারকৃত `Anonymous` মোড ও `All Settings` শর্টকাট:** Community ট্যাবের নিচে মিনি প্রোফাইল বার, `🎭 Anonymous` (১-অন-১ এনোনিমাস চ্যাট ও মাস্ক মোড) এবং `⚙ All Settings` (Privacy, Notifications, Offline Mode, Backup, Admin Dashboard) শর্টকাট।
- **ফুল-স্ক্রিন Discord ভয়েস রুম ও ক্রিয়েটর কন্ট্রোল:** `VoiceRoomActivity` + `RECORD_AUDIO` পারমিশন, Category/Channel তৈরি-রিনেম-ডিলিট ও `amairsms://join/...` ডিপ-লিংক।

---

## 📥 Download Dual ABI APKs (`v4.6.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.6.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
