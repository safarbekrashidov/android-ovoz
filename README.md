# Ovoz — Android uchun ovoz bilan yozish klaviaturasi

Telefonda ovozni matnga aylantiradigan klaviatura. Internet shart emas:
Ovoz STT v1 220M (int8) modeli telefonning o'zida ishlaydi, ovoz hech qayerga
yuborilmaydi.

Ekran o'quvchi (TalkBack) uchun qilingan: bitta katta «Yozish» tugmasi, har bir
holat ovoz bilan e'lon qilinadi.

## Qanday ishlaydi

1. «Yozish» tugmasini bosasiz — yozuv boshlanadi.
2. «To'xtatish» tugmasini bosasiz.
3. Model matnga aylantiradi va matnni hozirgi matn maydoniga o'zi qo'yadi.
4. Natija ovoz bilan o'qiladi.

Boshqa qatorda «Bo'sh joy», «O'chirish» va «Qator» tugmalari bor.

## O'rnatish

1. APK ni telefonga o'rnating (noma'lum manbadan o'rnatishga ruxsat bering).
2. Ilovani ochib uch qadamni bajaring:
   - mikrofonga ruxsat bering;
   - modelni yuklang — 233 MB, bir marta, internet kerak;
   - klaviaturani yoqing va ro'yxatdan «Ovoz» ni tanlang.
3. Istalgan matn maydonida klaviaturani «Ovoz» ga almashtiring.

Model HuggingFace dan yuklanadi:
`ali10x/ovoz-stt-v1-220m/onnx/ctc.int8.onnx`. `features.onnx` va `tokens.json`
APK ichida (juda kichik).

## APK ni yig'ish

GitHub Actions o'zi yig'adi: `main` ga push qilinganda yoki Actions bo'limida
«Run workflow» bosilganda. Tayyor APK — Actions ishining oxiridagi
`ovoz-ime-debug` artefaktida.

Lokal yig'ish uchun Java 17 va Gradle 8.7 kerak:

    gradle assembleDebug

## Talablar

- Android 8.0 (API 26) yoki yuqori.
- Kamida 2 GB bo'sh joy: model 233 MB, ishlaganda xotirada ~600 MB.

## Tuzilishi

- `OvozIme.kt` — klaviatura oynasi va tugmalar.
- `Recorder.kt` — mikrofon, 16 kHz mono.
- `Recognizer.kt` — ONNX model, jimlik bo'yicha bo'lish va greedy decode.
- `ModelStore.kt` — modelni bir marta yuklab olish.
- `SetupActivity.kt` — ruxsat, model, klaviatura sozlash.

`Recognizer.kt` dagi mantiq `bin/ovoz2matn.py` bilan bir xil: 22 sekundlik
bo'laklar, BLANK_ID 59, takrorlarni yig'ish, oxiriga nuqta.
