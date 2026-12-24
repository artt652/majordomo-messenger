// navigator.mediaSession for WebView, which has none. Runs in every frame before the scripts of the page.
// The state goes to the app (MajordomoApp.mediaSession), commands come back through __majordomoMediaCommand.
(function () {
	if (window.__majordomoMediaCommand || !window.MajordomoApp || !window.MajordomoApp.mediaSession) return;
	var id = Math.random().toString(36).slice(2), handlers = {}, metadata = null, state = 'none', position = null, playing = false, queued = false, last = '';
	function Metadata(init) {
		init = init || {};
		this.title = String(init.title || '');
		this.artist = String(init.artist || '');
		this.album = String(init.album || '');
		this.artwork = (init.artwork || []).map(function (a) { return {src: new URL(a.src, location.href).href, sizes: a.sizes || '', type: a.type || ''}; });
	}
	function send() {
		if (queued) return;
		queued = true;
		Promise.resolve().then(function () {
			queued = false;
			var art = metadata && metadata.artwork.length ? metadata.artwork[metadata.artwork.length - 1].src : '';
			var data = {
				id: id, state: state != 'none' ? state : (metadata ? (playing ? 'playing' : 'paused') : 'none'),
				title: metadata ? metadata.title || document.title : '', artist: metadata ? metadata.artist : '', album: metadata ? metadata.album : '', artwork: art,
				duration: position ? position.duration : 0, position: position ? position.position : 0, rate: position ? position.playbackRate : 1,
				actions: Object.keys(handlers)
			};
			var json = JSON.stringify(data);
			if (json == last) return;
			last = json;
			window.MajordomoApp.mediaSession(json);
		});
	}
	var session = {
		get metadata() { return metadata; },
		set metadata(value) { metadata = value; send(); },
		get playbackState() { return state; },
		set playbackState(value) { state = value; send(); },
		setActionHandler: function (name, handler) {
			if (handler) handlers[name] = handler; else delete handlers[name];
			send();
		},
		setPositionState: function (value) {
			position = value && value.duration ? {duration: value.duration, position: value.position || 0, playbackRate: value.playbackRate || 1} : null;
			send();
		}
	};
	try { Object.defineProperty(navigator, 'mediaSession', {value: session, configurable: true}); } catch (e) { return; }
	window.MediaMetadata = Metadata;
	// pages that do not set playbackState
	['play', 'playing', 'pause', 'ended'].forEach(function (name) {
		document.addEventListener(name, function (e) { playing = !e.target.paused && !e.target.ended; if (metadata) send(); }, true);
	});
	// the app talks to the main frame, the player can be in any of them
	window.__majordomoMediaCommand = function (target, name, time) {
		if (target == id) {
			var details = {action: name};
			if (name == 'seekto') details.seekTime = time;
			if (handlers[name]) handlers[name](details);
			return;
		}
		for (var i = 0; i < window.frames.length; i++) window.frames[i].postMessage({majordomoMedia: [target, name, time]}, '*');
	};
	window.addEventListener('message', function (e) {
		if (e.source == window.parent && window.parent != window && e.data && e.data.majordomoMedia) window.__majordomoMediaCommand.apply(null, e.data.majordomoMedia);
	});
	window.addEventListener('pagehide', function () {
		if (!metadata) return;
		metadata = null;
		window.MajordomoApp.mediaSession(JSON.stringify({id: id, state: 'none'}));
	});
})();
