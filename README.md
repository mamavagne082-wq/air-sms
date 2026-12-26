# AM Air sms — Online, LAN & Offline DTN Mesh Chat 🚀

**AM Air sms** একটি আধুনিক WhatsApp Dark Mode-স্টাইল হাইব্রিড মেসেজিং অ্যাপ। এটি শুধু ইন্টারনেটের ওপর নির্ভরশীল নয়—**একই ওয়াইফাই রাউটার (LAN)**, **Google Nearby Connections (`P2P_CLUSTER`, API Key ছাড়াই)** এবং **DTN মাল্টি-হপ অফলাইন মেশ (Wi-Fi Direct / BLE / Bluetooth Classic)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত মেসেজ, ভয়েস নোট, ছবি ও কল আদান-প্রদান করতে পারে।

---

## ✨ মূল ফিচারসমূহ (`v2.0.0`)

- **Android 7.0+ (API 24) ও ডুয়াল-ABI APK:** GitHub Releases-এ একসাথে দুটি APK পাওয়া যায়—নতুন ফোনের জন্য `arm64-v8a` এবং পুরোনো ৩২-বিট Android 7/8/9 ফোনের জন্য `armeabi-v7a`।
- **৪-স্তরের স্মার্ট অটো-রাউটিং:** `Online (Internet)` → `LAN (Router/Hotspot)` → `Google Nearby Connections (P2P_CLUSTER)` → `Wi-Fi Direct / BLE / Bluetooth Classic`।
- **DTN Store-and-Forward মাল্টি-হপ মেশ (`TTL = 25`):** প্রাপক দূরে থাকলেও মেসেজ **Pending (`🕒`)** অবস্থায় সেভ থাকে এবং মাঝখানের ফোনে এনক্রিপ্টেড `relayBuffer`-এ সর্বোচ্চ ৪৮ ঘণ্টা (২০০ প্যাকেট / ২০ MB) চুপচাপ সংরক্ষিত থাকে। ইন্টারনেট ফিরে এলে বা কাছাকাছি এলেই অটোমেটিক সেন্ড হয়ে `✓` → `✓✓` হয়।
- **ভয়েস নোট ও ২৪ KB চাংকিং:** লো-বিটরেট (16 kbps mono AAC) ভয়েস নোট ও ৭২০px কমপ্রেসড ছবি **২৪ KB চাংক + CRC32** সহ অফলাইনে দ্রুত ট্রান্সফার হয়।
- **Google Nearby Connections (কোনো API Key লাগে না):** `play-services-nearby:19.3.0` সম্পূর্ণ ফ্রি—Google Cloud Console-এ কোনো কী বানাতে হয় না।
- **অফলাইন QR Code অ্যাড ও Contact Info:** ZXing দিয়ে অফলাইনে QR তৈরি/অ্যাড, `View Contact`, Nickname, Block/Unblock, Clear/Delete chat, মেসেজ **Edit / Delete for everyone**, এবং `MediaStore` Save-to-Gallery।
- **WhatsApp Dark Mode UI ও স্ট্রিক্ট Gmail OTP গেট:** Google Apps Script OTP ভেরিফিকেশন, Profile DP sync (`AVATAR_SYNC`), ফুল-স্ক্রিন `CallActivity` (টপ মিনি কল বার ও PiP), এবং ইন-অ্যাপ অটো-আপডেটার।

---

## 📶 অফলাইনে কল ও মেসেজ কীভাবে যায়?

- **কোনো মোবাইল ডাটা বা MB লাগবে না!** (০ MB থাকলেও চলবে।)
- তবে ফিজিক্যাল সিগন্যাল পাঠানোর জন্য দুইটি ফোনেই নিচের ৩টি সুইচ **ON** থাকতে হবে:
  1. **Wi-Fi ON** *(ইন্টারনেট বা রাউটারে কানেক্ট করার দরকার নেই—Wi-Fi Direct ও Nearby-এর জন্য শুধু ON রাখুন)*
  2. **Bluetooth ON** *(BLE/Bluetooth Classic ও Nearby ডিসকভারির জন্য)*
  3. **Location (GPS) ON** *(Android-এর নিয়ম অনুযায়ী স্ক্যানিংয়ের জন্য বাধ্যতামূলক)*
- **Settings → Disable Battery Optimization** অন রাখলে ব্যাকগ্রাউন্ডে `RelayService` কখনো বন্ধ হবে না।

---

## 📥 ডাউনলোড (Dual-ABI APK)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v2.3.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

- নতুন 64-bit ফোন (Android 10–15): `app-arm64-v8a-release.apk`
- পুরোনো 32-bit ফোন (Android 7/8/9): `app-armeabi-v7a-release.apk`

---

## 🔒 নিরাপত্তা ও গোপনীয়তা

- সকল মেসেজ প্রেরকের ফোনে **AES-256-GCM** দিয়ে এনক্রিপ্ট হয়ে তারপর নেটওয়ার্কে যায়।
- মাঝখানের ফোনগুলো কেবল এনক্রিপ্টেড প্যাকেট রিলে করে; তারা কোনো টেক্সট, ভয়েস বা ফাইল দেখতে পারে না এবং কোনো নোটিফিকেশনও পায় না।
