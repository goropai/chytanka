"""Створює тихі тестові аудіокниги. Запуск: python qa/tools/make_audio.py <тека>"""
import os, sys, wave
out = sys.argv[1]
def track(book, name, seconds):
    os.makedirs(os.path.join(out, book), exist_ok=True)
    with wave.open(os.path.join(out, book, name + '.wav'), 'wb') as f:
        f.setnchannels(1); f.setsampwidth(2); f.setframerate(8000); f.writeframes(b'\x20\x00\xe0\xff' * 4000 * seconds)
track('QA Audio Long', '01 QA', 60); track('QA Audio Long', '02 QA', 60)
track('QA Audio Short', '01 QA', 12)
track('QA Audio Damaged', '02 QA', 60)
with open(os.path.join(out, 'QA Audio Damaged', '01 QA.wav'), 'wb') as f: f.write(b'\x13\x37' * 50000)
