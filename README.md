# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v3.9.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং ও কলিং অ্যাপ। এটি **Online-First (MQTT-over-WSS গ্লোবাল সিগন্যালিং + WebRTC / Cloudflare Realtime TURN)** এবং ঐচ্ছিক **LAN / Nearby Mesh / DTN (TTL = 25)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v3.9.0`)

- **আল্ট্রা-লো-ল্যাটেন্সি WebRTC + Cloudflare TURN (`turn.cloudflare.com`):** ৩০–৬০ ms লো-ল্যাটেন্সি **Opus (48 kHz, FEC, DTX অফ)** ভয়েস ও নেটওয়ার্ক-অ্যাডাপ্টিভ **HD ভিডিও কল** (`Wi-Fi <-> Mobile Data` হ্যান্ডঅফে অটো ICE Restart সহ)।
- **গ্লোবাল `"online"` প্রেজেন্স ও তাৎক্ষণিক ডেলিভারি (`✓✓`):** Robi / Banglalink / GP / Wi-Fi সব নেটওয়ার্কে MQTT **LWT + Retained Presence** এবং `NetworkCallback` অটো-রিকানেক্ট।
- **Facebook / Instagram-স্টাইল Blue Verified ব্যাজ (`✓`) ও লাইভ RBAC:** Owner (গোল্ড), Admin (`#1877F2` নীল), ও Moderator (টিল শিল্ড) ব্যাজ; রিটেইনড স্টাফ রোস্টার ও **Trust & Safety Admin Dashboard**।
- **Anonymous Stranger Chat ও AM Air Community:** `Chats • Community • Requests • Calls` ৪-ট্যাব নেভিগেশন, ইন্টারেস্ট-ম্যাচড সম্পূর্ণ অ্যানোনিমাস Stranger Chat (কোনো ব্যাজ বা পরিচয় প্রকাশ হয় না), পোল ও ভয়েস লাউঞ্জ।
- **E2EE ও প্রাইভেট Google Drive ব্যাকআপ (`appDataFolder`):** AES-256-GCM + ECDH (`secp256r1`), কোনো ইমেইল বা ফোন নম্বর কখনো অন্য ইউজারের কাছে যায় না; `.ambak` ও Drive এনক্রিপ্টেড চ্যাট ব্যাকআপ।
- **ডুয়াল-ABI রিলিজ APK ও ইন-অ্যাপ অটো-আপডেটার:** নতুন ৬৪-বিট (`arm64-v8a`) ও পুরোনো ৩২-বিট (`armeabi-v7a`) ফোনের জন্য আলাদা হালকা APK এবং রেট-লিমিট-মুক্ত `version.json` আপডেটার।

---

## 📥 Download Dual ABI APKs (`v3.9.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v3.9.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

- **নতুন 64-bit ফোন (Android 10–15):** [`app-arm64-v8a-release.apk`](https://github.com/mamavagne082-wq/air-sms/releases/latest/download/app-arm64-v8a-release.apk)
- **পুরোনো 32-bit ফোন (Android 7/8/9):** [`app-armeabi-v7a-release.apk`](https://github.com/mamavagne082-wq/air-sms/releases/latest/download/app-armeabi-v7a-release.apk)

---

## 📶 ঐচ্ছিক অফলাইন LAN ও Mesh মোড কীভাবে কাজ করে?

- অ্যাপটি ডিফল্টভাবে সম্পূর্ণ **Online Mode**-এ চলে (ব্যাটারি সাশ্রয়ী ও শূন্য রেডিও কনফ্লিক্ট—অটোমেটিক Bluetooth চালু করে না)।
- **Settings → Network & Offline Mesh** চালু করলে একই Wi-Fi রাউটার (LAN), Google Nearby (`P2P_CLUSTER`), ও Wi-Fi Direct/BLE মেশের মাধ্যমে ০ MB ইন্টারনেটেও চ্যাট করা যায়।

---

## 🔒 নিরাপত্তা ও গোপনীয়তা

- সকল প্রাইভেট মেসেজ প্রেরকের ফোনে **AES-256-GCM** দিয়ে এনক্রিপ্ট হয়ে তারপর নেটওয়ার্কে যায়; কেবল `@username` ও `ID` প্রদর্শিত হয়।
- **Anti-Tamper (`SecurityGuard`)** এবং R8 অবফাস্কেশন অফিসিয়াল সাইনিং ছাড়া রিপ্যাকেজিং প্রতিরোধ করে।
