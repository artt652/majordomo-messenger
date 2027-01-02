# Файлы синтеза речи для страницы приложения

В APK не входят: приложение скачивает их по кнопке с экрана «Речь на устройстве». Адреса, размеры и суммы — в `SpeechPack.kt`, ссылки ведут на конкретный коммит.

| Файл | Откуда | Лицензия |
|---|---|---|
| `voice.wasm`, `voice-relaxed.wasm` | нейросеть [sanoTTS](https://github.com/Ampixa/sanoTTS) `d6268ef` со свёртками из [sanotts-engine](https://github.com/artt652/sanotts-engine) (`src/piperlite-threads.patch`), сборка — `build.sh` | сеть — MIT, правки — GPL-3.0 |
| `snt_g2p.js`, `snt_g2p.wasm`, `snt_g2p.data.gz` | фонемизатор espeak-ng из sanoTTS, без изменений | GPL-3.0 |
| `ru_dict.gz` | русский словарь: espeak-ng 1.52.0 и дополнения [majordomo-sanotts](https://github.com/artt652/majordomo-sanotts), собран `sanotts_cli --compile-dict` | GPL-3.0 |

Голос и распознавание скачиваются из своих репозиториев: `irina` — sanotts-engine, программа и модель — [TinyASR](https://github.com/dkaraush/tinyasr) (Apache-2.0), определение речи — [Silero VAD](https://github.com/snakers4/silero-vad) (MIT).
