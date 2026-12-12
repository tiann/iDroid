// SPDX-License-Identifier: GPL-3.0-or-later

// What iOS plays (Music, Podcasts, an app's audio with Now Playing info), for Android's media
// controls, and those controls back. MediaRemote, which Control Center's player and the Lock
// Screen read, has the now-playing app's info; this module reads it every kPeriod seconds
// and writes it to kFile when it changed:
//   1 TAB SEQ TAB PLAYING TAB TITLE TAB ARTIST TAB ALBUM TAB DURATION TAB ELAPSED TAB ART
// PLAYING 1 or 0, DURATION and ELAPSED in seconds (-1: not known), ART a revision of the
// artwork it wrote to kArtFile, which changes with its content (0: none); in the texts a tab is a space and a line break one
// too. Nothing playing (no title): a line with PLAYING 0 and empty texts. The app
// (NowPlaying.java) shows it as a media notification.
//
// The app's controls come back through kCommandFile when the panel link is not there to
// carry them as media keys (the app is not on the screen), one line each, oldest first:
//   1 SEQ play|pause|toggle|next|previous
// SEQ grows; each line with a SEQ above the last one done goes to the now-playing app
// through MRMediaRemoteSendCommand, in order, so two quick presses are two commands.
#include "hostd.h"

#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

static const char kName[] = "nowplaying";
static const char kFile[] = "nowplaying";
static const char kArtFile[] = "nowplaying-art";
static const char kCommandFile[] = "nowplaying-cmd";
static const double kPeriod = 1;

typedef void (*GetInfo)(dispatch_queue_t, void (^)(CFDictionaryRef));
typedef void (*GetPlaying)(dispatch_queue_t, void (^)(Boolean));
typedef Boolean (*SendCommand)(int, CFDictionaryRef);
static GetInfo g_info;
static GetPlaying g_playing;
static SendCommand g_send;

// MRMediaRemoteCommand.
enum { kPlay = 0, kPause = 1, kToggle = 2, kNext = 4, kPrevious = 5 };

static char g_last[4096];
static long long g_seq;
static long long g_command_seq = -1;
static NSUInteger g_art_hash;

static void field(id v, char* out, size_t size) {
  const char* in = [v isKindOfClass:[NSString class]] ? [(NSString*)v UTF8String] : "";
  size_t n = 0;
  for (; in && *in && n + 1 < size; ++in) out[n++] = (*in == '\t' || *in == '\n' || *in == '\r') ? ' ' : *in;
  out[n] = 0;
}

static double number(id v) {
  return [v respondsToSelector:@selector(doubleValue)] ? [(NSNumber*)v doubleValue] : -1;
}

static void publish(NSDictionary* info, bool playing) {
  char title[512], artist[512], album[512];
  field(info[@"kMRMediaRemoteNowPlayingInfoTitle"], title, sizeof title);
  field(info[@"kMRMediaRemoteNowPlayingInfoArtist"], artist, sizeof artist);
  field(info[@"kMRMediaRemoteNowPlayingInfoAlbum"], album, sizeof album);
  double duration = number(info[@"kMRMediaRemoteNowPlayingInfoDuration"]);
  double elapsed = number(info[@"kMRMediaRemoteNowPlayingInfoElapsedTime"]);
  // ElapsedTime is as of the info's Timestamp; while playing, it has moved on since.
  id stamp = info[@"kMRMediaRemoteNowPlayingInfoTimestamp"];
  double rate = number(info[@"kMRMediaRemoteNowPlayingInfoPlaybackRate"]);
  if (elapsed >= 0 && playing && rate > 0 && [stamp isKindOfClass:[NSDate class]])
    elapsed += -[(NSDate*)stamp timeIntervalSinceNow] * rate;
  if (!*title) playing = false;

  NSData* art = [info[@"kMRMediaRemoteNowPlayingInfoArtworkData"] isKindOfClass:[NSData class]]
                    ? info[@"kMRMediaRemoteNowPlayingInfoArtworkData"]
                    : nil;
  NSUInteger art_hash = art ? art.length * 31 + art.hash : 0;
  if (art_hash != g_art_hash) {
    g_art_hash = art_hash;
    if (art && !idhost_write_bytes(kArtFile, art.bytes, art.length)) idhost_log(kName, "cannot write %s", kArtFile);
  }

  // What says the same: the texts, playing or not, the artwork, the position to 5 s.
  char key[sizeof g_last];
  snprintf(key, sizeof key, "%d\t%s\t%s\t%s\t%.0f\t%.0f\t%lu", playing, title, artist, album, duration,
           elapsed < 0 ? -1 : floor(elapsed / 5), (unsigned long)art_hash);
  if (!strcmp(key, g_last)) return;
  strcpy(g_last, key);
  char line[2048];
  snprintf(line, sizeof line, "1\t%lld\t%d\t%s\t%s\t%s\t%.1f\t%.1f\t%lu\n", ++g_seq, playing, title, artist, album,
           duration, elapsed, (unsigned long)art_hash);
  if (!idhost_write(kFile, line)) idhost_log(kName, "cannot write %s", kFile);
}

static void poll_info(dispatch_queue_t queue) {
  g_info(queue, ^(CFDictionaryRef raw) {
    NSDictionary* info = (__bridge NSDictionary*)raw;
    if (!g_playing) {
      publish(info, number(info[@"kMRMediaRemoteNowPlayingInfoPlaybackRate"]) > 0);
      return;
    }
    g_playing(queue, ^(Boolean playing) {
      publish(info, playing);
    });
  });
}

static void command_line(const char* line, bool first_read) {
  int version = 0;
  long long seq = 0;
  char word[16];
  if (sscanf(line, "%d %lld %15s", &version, &seq, word) != 3 || version != 1 || seq <= g_command_seq) return;
  g_command_seq = seq;
  if (first_read && time(NULL) * 1000LL - seq > 10000) return;  // from before this run: stale
  int cmd = !strcmp(word, "play")       ? kPlay
            : !strcmp(word, "pause")    ? kPause
            : !strcmp(word, "toggle")   ? kToggle
            : !strcmp(word, "next")     ? kNext
            : !strcmp(word, "previous") ? kPrevious
                                        : -1;
  if (cmd < 0 || !g_send) return;
  Boolean ok = g_send(cmd, NULL);
  idhost_log(kName, "%s: %s", word, ok ? "sent" : "refused");
}

static void command(const char* text) {
  bool first_read = g_command_seq < 0;
  for (const char* line = text; line && *line;) {
    command_line(line, first_read);
    line = strchr(line, '\n');
    if (line) line++;
  }
}

static void start(dispatch_queue_t queue) {
  g_seq = (long long)time(NULL) * 1000;
  void* mr = idhost_framework(kName, "MediaRemote");
  if (!mr) return;
  g_info = (GetInfo)dlsym(mr, "MRMediaRemoteGetNowPlayingInfo");
  g_playing = (GetPlaying)dlsym(mr, "MRMediaRemoteGetNowPlayingApplicationIsPlaying");
  g_send = (SendCommand)dlsym(mr, "MRMediaRemoteSendCommand");
  if (!g_info) {
    idhost_log(kName, "MediaRemote has no MRMediaRemoteGetNowPlayingInfo");
    return;
  }
  if (!g_send) idhost_log(kName, "MediaRemote has no MRMediaRemoteSendCommand: no controls from Android");
  idhost_every(queue, kPeriod, ^{
    poll_info(queue);
  });
  idhost_watch(queue, kCommandFile, 0.25, ^(const char* text) {
    command(text);
  });
}

IDHOST_MODULE(nowplaying, start)
