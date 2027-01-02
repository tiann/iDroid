# SPDX-License-Identifier: GPL-3.0-or-later
"""Headphones unplugged or out of reach: iOS pauses, instead of going on from the phone's speaker."""

import unittest

import audio_stubs

START = """
    service(true);
    AudioLink link = new AudioLink();
    link.start(app, new java.io.File("audio.sock"));
"""
NOISY = "app.broadcast(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY);\n"
LISTENING = 'check(until(() -> app.receivers.size() == 1, 3000), "nothing listens");\n'  # sound shows that by itself
PLAYING = 'sound();\ncheck(until(Fixture::heard, 3000), "not heard");\n'
PAUSED = 'check(until(() -> PanelLink.keys.contains(PanelLink.USAGE_PAUSE), 1000), "the music goes on aloud");\n'


class AudioNoisyTest(unittest.TestCase):
    def test_pauses_in_front(self):
        audio_stubs.run(self, START + PLAYING + NOISY + PAUSED + """
            Thread.sleep(300);
            check(PanelLink.keys.size() == 1, "keys " + PanelLink.keys);
        """)

    def test_pauses_in_the_background(self):
        audio_stubs.run(self, START + PLAYING + "onMain(() -> leave(link));\n" + NOISY + PAUSED)

    def test_nothing_plays(self):
        audio_stubs.run(self, START + LISTENING + NOISY + """
            Thread.sleep(300);
            check(PanelLink.keys.isEmpty(), "a key for silence");
        """)

    def test_silenced_by_another_app(self):
        audio_stubs.run(self, START + PLAYING + """
            app.audio.takenByAnother();
            check(until(() -> !link.playing(), 1000), "still plays");
        """ + NOISY + """
            Thread.sleep(300);
            check(PanelLink.keys.isEmpty(), "a key for a sound nobody hears");
        """)

    def test_muted_by_a_call(self):
        # The focus comes back after the call, and with it the sound, aloud.
        audio_stubs.run(self, START + PLAYING + """
            onMain(() -> app.audio.owner.listener.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT));
            check(until(() -> !heard(), 1000), "plays over the call");
        """ + NOISY + PAUSED)

    def test_macos_plays_on(self):
        audio_stubs.run(self, "Device.ios = false;\n" + START + PLAYING + NOISY + """
            Thread.sleep(300);
            check(PanelLink.keys.isEmpty(), "a key for macOS");
        """)

    def test_ends_with_the_link(self):
        audio_stubs.run(self, START + PLAYING + """
            check(app.receivers.size() == 1, "nothing listens");
            link.stop();
            check(until(app.receivers::isEmpty, 2000), "a receiver is left");
        """)


if __name__ == "__main__":
    unittest.main()
