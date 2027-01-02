# AM Air sms — Global Messaging, Community & WebRTC Calling 🚀

[![Latest Release](https://img.shields.io/badge/Latest%20Release-v4.4.0-25D366?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%E2%80%9334)-1877F2?style=for-the-badge)](https://github.com/mamavagne082-wq/air-sms/releases/latest)

**AM Air sms** একটি WhatsApp / Messenger / Telegram / Discord-হাইব্রিড প্রাইভেসি-ফার্স্ট মেসেজিং, কমিউনিটি ও কলিং অ্যাপ। এটি **Firebase (Firestore + Auth + FCM) + MQTT-over-WSS + Cloudflare Realtime TURN** এবং Bluetooth-মুক্ত **Wi-Fi Direct / NSD MeshRelayManager (Offline-to-Online Bridge)**-এর মাধ্যমে **Android 7.0 থেকে 15** পর্যন্ত সব ফোনে দ্রুত কাজ করে।

---

## ✨ মূল ফিচারসমূহ (`v4.4.0`)

- **নতুন Facebook Lite + Instagram হাইব্রিড `Friends` ট্যাব:** পরিচ্ছন্ন **`Friends`** হেডার + টপ-রাইট **Live Search (`🔍`)** (Name, `@username` ও `User ID` দিয়ে রিয়েল-টাইম সার্চ), এবং ৪টি ফিল্টার চিপ (**`Suggestions` | `Your friends` | `Followers` | `All members`**)।
- **ইনস্ট্যান্ট Follow -> Follow Back = Friends:** `Follow` / `Add Friend` ট্যাপ করলেই **Optimistic UI** ও Firestore (`followers` / `friend_requests` / `following` / `friends`) দিয়ে রিয়েল-টাইমে সিঙ্ক হয়; অপর পাশ থেকে **`Follow Back`** বা **`Confirm`** করলে উভয়েই স্বয়ংক্রিয়ভাবে মিউচুয়াল **`Friends`** হয়ে যায়।
- **সম্পূর্ণ ইউজার প্রোফাইল পেজ (`UserProfileActivity`):** যেকোনো ইউজারের Avatar, নাম বা `@username`-এ ট্যাপ করলে বড় DP, Blue Verified (`✓`), Bio, Friends/Followers/Following সংখ্যা এবং প্রাসঙ্গিক অ্যাকশন দেখা যায় (কখনোই Gmail বা ফোন নম্বর দেখায় না)।
- **পরিচ্ছন্ন `Your friends` ও `Followers` রো ডিজাইন:** `Your friends`-এ `{count} friends | {activeCount} active`, সবুজ Active ডট, শুধুই **Message আইকন** ও **`⋮` বটম শীট মেনু** (`View Profile`, `Message`, `Unfriend`, `Unfollow`, `Block`); এবং `Friend requests (count) + See All` ও Instagram-স্টাইল `Follow Back + ×`।
- **ইনস্ট্যান্ট ১০৮০px WebP ফটো/ভয়েস + প্রাইভেসি কন্ট্রোল:** `Settings -> Privacy` (`Who can send me requests?`: `Everyone / Followers only / No one`), Discord ২-কলাম কমিউনিটি হাব, **Cloudflare TURN WebRTC কল**, Zero Startup Popups ও Bluetooth-মুক্ত অফলাইন মেশ।

---

## 📥 Download Dual ABI APKs (`v4.4.0`)

👉 **[ডাউনলোড করুন: AM Air sms Latest Release (v4.4.0)](https://github.com/mamavagne082-wq/air-sms/releases/latest)**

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
