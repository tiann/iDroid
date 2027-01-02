# SPDX-License-Identifier: GPL-3.0-or-later
"""Another app's sound takes the audio focus for good while iDroid is behind it.

A game keeps its sound going without a gap, so there is no next sound for which the link asks
for the focus again: coming back to iDroid has to.
"""

import unittest

import audio_stubs

# A game plays with background sound on.
PLAYS = """
    service(true);
    AudioLink link = new AudioLink();
    link.start(app, new java.io.File("audio.sock"));
    sound();
    check(until(Fixture::heard, 3000), "the game is not heard");
"""
# Then iDroid goes behind, and another app plays.
AWAY = PLAYS + """
    onMain(() -> leave(link));
    Thread.sleep(200);
    check(heard(), "not heard in the background");
    app.audio.takenByAnother();
    check(until(() -> android.media.AudioTrack.last.volume == 0, 1000), "plays over the other app");
"""


class AudioFocusTest(unittest.TestCase):
    def test_a_game_is_heard_again_on_return(self):
        audio_stubs.run(self, AWAY + """
            onMain(() -> check(BackgroundService.takeAudio() == link, "the link is gone"));
            check(until(Fixture::heard, 3000), "iDroid is back in front, and the game stays silent");
            check(app.audio.requests == 2, app.audio.requests + " requests");
        """)

    def test_paused_music_leaves_the_other_app_alone(self):
        # iOS has paused, and still sends silence for some seconds.
        audio_stubs.run(self, AWAY + """
            sample = -0f;
            Thread.sleep(200);
            onMain(BackgroundService::takeAudio);
            Thread.sleep(1200);
            sample = 1e-6f;
            Thread.sleep(200);
            check(app.audio.requests == 1, "stopped the other app's music for silence");
            sample = 0.1f;
            check(until(Fixture::heard, 3000), "played again in the same burst, and silent");
        """)

    def test_what_counts_as_a_sound(self):
        audio_stubs.run(self, """
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            check(!AudioLink.sounds(b.array(), 16, 32) && !AudioLink.sounds(b.array(), 16, 16), "zeros");
            check(!AudioLink.sounds(b.putFloat(12, -0f).array(), 16, 32), "minus zero");
            check(AudioLink.sounds(b.putFloat(12, -0.001f).array(), 16, 32), "a quiet float");
            check(!AudioLink.sounds(b.array(), 12, 32), "past the end");
            check(!AudioLink.sounds(b.putInt(12, 0).putShort(14, (short) -1).array(), 16, 16), "the last bit");
            check(AudioLink.sounds(b.putShort(14, Short.MIN_VALUE).array(), 16, 16), "a loud sample");
        """)

    def test_away_again_before_a_sound(self):
        audio_stubs.run(self, AWAY + """
            sample = -0f;
            Thread.sleep(200);
            onMain(BackgroundService::takeAudio);
            onMain(() -> leave(link));
            sample = 0.1f;
            Thread.sleep(1200);
            check(app.audio.requests == 1 && !heard(), "took the focus from behind the other app");
        """)

    def test_a_new_theme_is_not_a_return(self):
        # In split screen, beside the app that took the focus.
        audio_stubs.run(self, PLAYS + """
            app.audio.takenByAnother();
            check(until(() -> android.media.AudioTrack.last.volume == 0, 1000), "plays over the other app");
            recreate(link);
            Thread.sleep(1200);
            check(app.audio.requests == 1 && !heard(), "took the focus though the user never left");
            check(PanelLink.keys.isEmpty(), "iOS was asked to pause");
            onMain(() -> leave(link));
            Thread.sleep(200);
            onMain(BackgroundService::takeAudio);
            check(until(Fixture::heard, 3000), "silent after leaving and returning");
        """)

    def test_a_new_theme_on_return(self):
        # Changed in Settings: the panel is back, and is made again at once.
        audio_stubs.run(self, AWAY + """
            sample = -0f;
            Thread.sleep(200);
            onMain(BackgroundService::takeAudio);
            recreate(link);
            Thread.sleep(200);
            check(app.audio.requests == 1, "stopped the other app's music for silence");
            sample = 0.1f;
            check(until(Fixture::heard, 3000), "iDroid is back in front, and the game stays silent");
        """)

    def test_silent_while_away(self):
        audio_stubs.run(self, AWAY + """
            Thread.sleep(1500);
            check(app.audio.requests == 1 && !heard(), "took the focus back from behind the other app");
            check(PanelLink.keys.contains(PanelLink.USAGE_PAUSE), "iOS was not asked to pause");
        """)

    def test_return_in_silence_asks_for_nothing(self):
        audio_stubs.run(self, AWAY + """
            silence();
            check(until(() -> !android.media.AudioTrack.last.on, 2000), "the track goes on");
            onMain(BackgroundService::takeAudio);
            Thread.sleep(1200);
            check(app.audio.requests == 1, "took the focus with nothing to play");
            sound();
            check(until(Fixture::heard, 3000), "the next sound is not heard");
        """)


if __name__ == "__main__":
    unittest.main()
