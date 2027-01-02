# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.5.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.5.0`)

- **ফুল-স্ক্রিন Discord ভয়েস রুম (`VoiceRoomActivity`):** যেকোনো `🔊 Voice Channel` ট্যাপ করলেই তাৎক্ষণিক `RECORD_AUDIO` পারমিশন চেক করে গাঢ় Discord-স্টাইল ভয়েস স্টেজ ওপেন হয় — গ্রিন স্পিকিং রিংসহ সার্কুলার অ্যাভাটার গ্রিড, **`Add people to Voice Chat`** ব্যানার, ইন-কল টেক্সট চ্যাট, Speaker টগল, Camera/Mic/Screen-Share ডক ও **Cloudflare Realtime TURN Opus অডিও**।
- **ক্রিয়েটরের সম্পূর্ণ কন্ট্রোল (Discord + Telegram + WhatsApp/Messenger):** `+` বাটনে ট্যাপ করে **Community Server**, **Broadcast Channel** বা **Group Chat** তৈরি করার পাশাপাশি নির্মাতা নিজেই **Category ও Text/Announcement/Voice Channel তৈরি, রিনেম ও ডিলিট**, **Server নাম/আইকন এডিট বা সম্পূর্ণ ডিলিট**, **Add/Kick/Ban/Mute/Force-Mute Mic**, ও **Admin/Moderator** নিয়োগ করতে পারবেন (`@alaminislam3829` | `985487` স্থায়ী Global Owner)।
- **স্মার্ট Deep-Link ও রেফারেল ইনভাইট (`amairsms://join/...`):** প্রতিটি Server, Channel, Group ও Voice Room-এর নিজস্ব ডিরেক্ট ওপেন লিংক (`amairsms://join/{type}/{id}`) ও GitHub APK ডাউনলোড রেফারেল লিংক শেয়ার করা যায়; নতুন ইউজার অ্যাপ ইনস্টল করে লগইন করলেই স্বয়ংক্রিয়ভাবে ইনভাইটেড কমিউনিটিতে যুক্ত হয় (`pending_invite_code`)।
- **Facebook Lite + Instagram হাইব্রিড `Friends` ট্যাব ও প্রোফাইল পেজ:** লাইভ Firestore সার্চ, `Suggestions | Your friends | Followers | All members` চিপ, Follow -> Follow Back = mutual Friends, ক্লিকেবল `UserProfileActivity`, প্রাইভেসি কন্ট্রোল ও ১০৮০px WebP অপ্টিমিস্টিক ফটো।
- **Zero Startup Popups & Bluetooth-মুক্ত Wi-Fi Mesh:** শুধু ইন্টারনেট না থাকলে Quick Share স্টাইল `Enable Offline Mode` শীট, Paid Verified (`1M / 1Y / Lifetime / Manual`), ও Google Drive `appDataFolder` ব্যাকআপ।

---

## 📥 Download Dual ABI APKs (`v4.5.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.5.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
