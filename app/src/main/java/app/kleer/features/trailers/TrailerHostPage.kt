package app.kleer.features.trailers

/**
 * The only page the trailer WebView loads: black, YouTube's IFrame Player API from its official domain, the player
 * filling the page with YouTube's own controls and keyboard off, and a tiny `kleer` object the app drives
 * (play, pause, seek). It reports to `KleerBridge` (state, time, error); nothing else crosses.
 * [youTubeId] must already be checked (11 letters, digits, `-`, `_`); [origin] is the page's own base URL.
 */
internal fun hostPage(youTubeId: String, origin: String): String {
    require(youTubeId.matches(Regex("[A-Za-z0-9_-]{11}")))
    return """<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="strict-origin-when-cross-origin">
<style>html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}#player{position:fixed;inset:0;width:100%;height:100%}</style>
</head><body><div id="player"></div>
<script>
var bridge = window.KleerBridge || { ready:function(){}, state:function(){}, time:function(){}, error:function(){} };
var player = null, timer = null;
window.kleer = {
  play: function(){ if (player) player.playVideo(); },
  pause: function(){ if (player) player.pauseVideo(); },
  seek: function(s){ if (player) player.seekTo(s, true); }
};
function report(){ if (player && player.getCurrentTime) bridge.time(player.getCurrentTime() || 0, player.getDuration() || 0); }
function onYouTubeIframeAPIReady(){
  player = new YT.Player('player', {
    width: '100%', height: '100%', videoId: '$youTubeId',
    playerVars: { autoplay: 1, controls: 0, disablekb: 1, fs: 0, rel: 0, iv_load_policy: 3, playsinline: 1,
      cc_load_policy: 0, enablejsapi: 1, origin: '$origin' },
    events: {
      onReady: function(e){ bridge.ready(); e.target.playVideo(); },
      onStateChange: function(e){ bridge.state(e.data); report();
        if (e.data === 1 && !timer) timer = setInterval(report, 500);
        if (e.data !== 1 && timer) { clearInterval(timer); timer = null; } },
      onError: function(e){ bridge.error(e.data); },
      onAutoplayBlocked: function(){ bridge.error(-2); }
    }
  });
}
</script>
<script src="https://www.youtube.com/iframe_api"></script>
</body></html>"""
}
