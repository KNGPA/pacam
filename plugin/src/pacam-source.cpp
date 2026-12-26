// PACAM : le téléphone comme caméra dans OBS.
#include "decoder.hpp"
#include "hotspot.hpp"
#include "net.hpp"
#include "usb.hpp"
#include "../deps/qrcodegen/qrcodegen.hpp"

#include <obs-module.h>
#include <util/dstr.h>
#include <util/platform.h>
extern "C" {
#include <libavutil/frame.h>
}

#include <chrono>
#include <cstring>
#include <mutex>
#include <random>
#include <string>
#include <thread>
#include <vector>

OBS_DECLARE_MODULE()
OBS_MODULE_USE_DEFAULT_LOCALE("pacam", "fr-FR")

#define T(s) obs_module_text(s)
#define plog(level, fmt, ...) blog(level, "[PACAM] " fmt, ##__VA_ARGS__)

static constexpr uint16_t PORT = 5757;
static constexpr int PROTO = 1;
static constexpr uint32_t MAX_PACKET = 16u << 20;

enum PacketType : uint8_t {
	PT_HELLO = 1,
	PT_FORMAT = 2,
	PT_VIDEO = 3,
	PT_AUDIO = 4,
	PT_PONG = 6,
	PT_C_HELLO = 16,
	PT_C_COMMAND = 17,
	PT_C_KEYFRAME = 18,
	PT_C_PING = 19,
};

// ------------------------------------------------- Identité et réseau partagés

static std::string g_id, g_ssid, g_pass;
static std::mutex g_hotspot_mutex;
static Hotspot *g_hotspot = nullptr;
static int g_hotspot_users = 0;

static std::string random_text(size_t n)
{
	// Sans 0/O, 1/l/I : le mot de passe doit pouvoir être recopié à la main.
	static const char set[] = "abcdefghjkmnpqrstuvwxyz23456789";
	std::random_device rd;
	std::uniform_int_distribution<size_t> d(0, sizeof(set) - 2);
	std::string s;
	while (s.size() < n)
		s += set[d(rd)];
	return s;
}

static void load_identity()
{
	char *dir = obs_module_config_path("");
	if (dir)
		os_mkdirs(dir);
	bfree(dir);
	char *path = obs_module_config_path("pacam.json");
	obs_data_t *d = path && os_file_exists(path) ? obs_data_create_from_json_file(path) : nullptr;
	if (!d)
		d = obs_data_create();
	g_id = obs_data_get_string(d, "id");
	g_ssid = obs_data_get_string(d, "ssid");
	g_pass = obs_data_get_string(d, "password");
	if (g_id.empty() || g_ssid.empty() || g_pass.size() < 8) {
		g_id = random_text(24);
		g_ssid = "PACAM-" + random_text(4);
		g_pass = random_text(12);
		obs_data_set_string(d, "id", g_id.c_str());
		obs_data_set_string(d, "ssid", g_ssid.c_str());
		obs_data_set_string(d, "password", g_pass.c_str());
		if (path)
			obs_data_save_json(d, path);
	}
	obs_data_release(d);
	bfree(path);
}

static void hotspot_acquire()
{
	std::lock_guard<std::mutex> l(g_hotspot_mutex);
	if (g_hotspot_users++ == 0) {
		if (!g_hotspot)
			g_hotspot = new Hotspot;
		g_hotspot->start(g_ssid, g_pass);
	}
}

static void hotspot_release()
{
	std::lock_guard<std::mutex> l(g_hotspot_mutex);
	if (--g_hotspot_users == 0 && g_hotspot)
		g_hotspot->stop();
}

static Hotspot::State hotspot_state(std::string *err = nullptr)
{
	std::lock_guard<std::mutex> l(g_hotspot_mutex);
	if (!g_hotspot)
		return Hotspot::State::Off;
	if (err)
		*err = g_hotspot->error();
	return g_hotspot->state();
}

// --------------------------------------------------------------------- Source

struct Config {
	std::string mode = "usb", device, address;
	int height = 0, fps = 0, mbps = 0;
	std::string codec;
	bool torch = false, mic = true, hw = true;

	bool same_link(const Config &o) const
	{
		return mode == o.mode && (mode != "usb" || device == o.device) &&
		       (mode != "wifi" || address == o.address);
	}
	bool same_command(const Config &o) const
	{
		return height == o.height && fps == o.fps && mbps == o.mbps && codec == o.codec && torch == o.torch;
	}
};

struct PacamSource {
	obs_source_t *source;
	std::thread thread;
	std::atomic<bool> stop{false};
	std::atomic<uint32_t> generation{0};
	std::mutex m; // protège cfg et status
	Config cfg;
	std::string status;
	std::string instance = random_text(16);
	int rotation = -1;
	uint32_t audio_rate = 48000;
	int audio_channels = 1;

	Config config()
	{
		std::lock_guard<std::mutex> l(m);
		return cfg;
	}
	void set_status(const std::string &s, bool refresh = false)
	{
		{
			std::lock_guard<std::mutex> l(m);
			if (status == s)
				return;
			status = s;
		}
		plog(LOG_INFO, "%s", s.c_str());
		if (refresh)
			obs_source_update_properties(source);
	}
	// Attend, mais se réveille dès qu'un réglage change ou à l'arrêt.
	void nap(int ms)
	{
		uint32_t g = generation;
		for (int i = 0; i < ms / 50 && !stop && g == generation; i++)
			os_sleep_ms(50);
	}

	void run();
	net::Socket open_link(const Config &c);
	void session(net::Socket sock, const Config &c);
	bool send(net::Socket &s, uint8_t type, const std::string &body = "");
	bool send_command(net::Socket &s, const Config &c);
	void output(const AVFrame *f);
	void show_qr();
};

static std::string trim(std::string s)
{
	auto b = s.find_first_not_of(" \t\r\n"), e = s.find_last_not_of(" \t\r\n");
	return b == std::string::npos ? "" : s.substr(b, e - b + 1);
}

bool PacamSource::send(net::Socket &s, uint8_t type, const std::string &body)
{
	std::string p(16, 0);
	p[0] = 'P';
	p[1] = 'C';
	p[2] = (char)type;
	for (int i = 0; i < 4; i++)
		p[4 + i] = (char)(body.size() >> (24 - 8 * i));
	p += body;
	return net::send_all(s, p.data(), p.size(), 2000, stop);
}

bool PacamSource::send_command(net::Socket &s, const Config &c)
{
	obs_data_t *d = obs_data_create();
	if (c.height)
		obs_data_set_int(d, "height", c.height);
	if (c.fps)
		obs_data_set_int(d, "fps", c.fps);
	if (c.mbps)
		obs_data_set_int(d, "mbps", c.mbps);
	if (!c.codec.empty())
		obs_data_set_string(d, "codec", c.codec.c_str());
	obs_data_set_bool(d, "torch", c.torch);
	std::string j = obs_data_get_json(d);
	obs_data_release(d);
	return send(s, PT_C_COMMAND, j);
}

net::Socket PacamSource::open_link(const Config &c)
{
	if (c.mode == "usb") {
		auto s = usb::open(c.device, PORT, stop);
		if (!s.ok())
			set_status(T("Status.UsbWait"));
		return s;
	}
	if (c.mode == "wifi") {
		std::string host = trim(c.address);
		if (!host.empty()) {
			auto s = net::connect(host, PORT, 2000);
			if (!s.ok())
				set_status(std::string(T("Status.NoAnswer")) + " " + host);
			return s;
		}
		auto found = net::scan(PORT, 700);
		if (!found.empty())
			return net::connect(found[0], PORT, 2000);
		set_status(T("Status.WifiWait"));
		return {};
	}
	std::string err;
	switch (hotspot_state(&err)) {
	case Hotspot::State::Failed:
		set_status(err, true);
		return {};
	case Hotspot::State::Ready:
		break;
	default:
		set_status(T("Status.HotspotStarting"));
		return {};
	}
	set_status(T("Status.HotspotReady"), true);
	show_qr();
	auto found = net::scan(PORT, 700, "192.168.137.");
	return found.empty() ? net::Socket() : net::connect(found[0], PORT, 2000);
}

void PacamSource::show_qr()
{
	using qrcodegen::QrCode;
	std::string text = "WIFI:T:WPA;S:" + g_ssid + ";P:" + g_pass + ";;";
	QrCode qr = QrCode::encodeText(text.c_str(), QrCode::Ecc::MEDIUM);
	const int margin = 4, scale = 20, n = qr.getSize() + 2 * margin, px = n * scale;
	std::vector<uint32_t> img((size_t)px * px);
	for (int y = 0; y < px; y++)
		for (int x = 0; x < px; x++)
			img[(size_t)y * px + x] = qr.getModule(x / scale - margin, y / scale - margin) ? 0xFF000000u
												       : 0xFFFFFFFFu;
	obs_source_frame f{};
	f.width = f.height = (uint32_t)px;
	f.format = VIDEO_FORMAT_BGRX;
	f.full_range = true;
	f.data[0] = (uint8_t *)img.data();
	f.linesize[0] = (uint32_t)px * 4;
	f.timestamp = os_gettime_ns();
	if (rotation != 0) {
		obs_source_set_async_rotation(source, 0);
		rotation = 0;
	}
	obs_source_output_video(source, &f);
}

void PacamSource::output(const AVFrame *f)
{
	obs_source_frame o{};
	bool full = f->color_range == AVCOL_RANGE_JPEG;
	switch (f->format) {
	case AV_PIX_FMT_NV12:
		o.format = VIDEO_FORMAT_NV12;
		break;
	case AV_PIX_FMT_YUVJ420P:
		full = true;
		[[fallthrough]];
	case AV_PIX_FMT_YUV420P:
		o.format = VIDEO_FORMAT_I420;
		break;
	default:
		return;
	}
	for (int i = 0; i < 3; i++) {
		o.data[i] = f->data[i];
		o.linesize[i] = (uint32_t)f->linesize[i];
	}
	o.width = (uint32_t)f->width;
	o.height = (uint32_t)f->height;
	o.timestamp = (uint64_t)f->pts * 1000;
	o.full_range = full;
	video_colorspace cs = f->colorspace == AVCOL_SPC_SMPTE170M || f->colorspace == AVCOL_SPC_BT470BG
				      ? VIDEO_CS_601
				      : VIDEO_CS_709;
	video_format_get_parameters_for_format(cs, full ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL, o.format,
					       o.color_matrix, o.color_range_min, o.color_range_max);
	obs_source_output_video(source, &o);
}

void PacamSource::session(net::Socket s, const Config &initial)
{
	Config cur = initial;
	{
		char host[256] = "OBS";
		gethostname(host, sizeof(host) - 1);
		obs_data_t *d = obs_data_create();
		obs_data_set_string(d, "app", "PACAM");
		obs_data_set_int(d, "proto", PROTO);
		obs_data_set_string(d, "id", g_id.c_str());
		obs_data_set_string(d, "source", instance.c_str());
		obs_data_set_string(d, "name", host);
		std::string j = obs_data_get_json(d);
		obs_data_release(d);
		if (!send(s, PT_C_HELLO, j))
			return;
	}

	Decoder dec;
	bool have_decoder = false, need_key = true, streaming = false;
	std::string phone, codec;
	int fw = 0, fh = 0;
	uint64_t last_ping = 0, last_rx = os_gettime_ns(), last_keyreq = 0;
	uint32_t gen = generation;
	std::vector<uint8_t> body;

	while (!stop) {
		uint64_t now = os_gettime_ns();
		if (now - last_ping > 1000000000ULL) {
			if (!send(s, PT_C_PING))
				break;
			last_ping = now;
		}
		if (gen != generation) {
			gen = generation;
			Config c = config();
			if (!c.same_link(cur))
				break;
			bool reopen = c.hw != cur.hw, command = !c.same_command(cur);
			cur = c;
			if (streaming && command && !send_command(s, c))
				break;
			if (reopen && have_decoder) {
				have_decoder = dec.open(codec, fw, fh, c.hw);
				need_key = true;
			}
		}
		int r = net::wait_readable(s, 100);
		if (r < 0)
			break;
		if (r == 0) {
			if (os_gettime_ns() - last_rx > 4000000000ULL)
				break;
			continue;
		}
		uint8_t h[16];
		if (!net::recv_all(s, h, 16, 4000, stop) || h[0] != 'P' || h[1] != 'C')
			break;
		uint32_t len = (uint32_t)h[4] << 24 | (uint32_t)h[5] << 16 | (uint32_t)h[6] << 8 | h[7];
		int64_t pts = 0;
		for (int i = 8; i < 16; i++)
			pts = pts << 8 | h[i];
		if (len > MAX_PACKET)
			break;
		body.resize(len);
		if (len && !net::recv_all(s, body.data(), len, 4000, stop))
			break;
		last_rx = os_gettime_ns();

		switch (h[2]) {
		case PT_HELLO: {
			obs_data_t *d = obs_data_create_from_json(std::string(body.begin(), body.end()).c_str());
			if (!d)
				return;
			std::string app = obs_data_get_string(d, "app"), state = obs_data_get_string(d, "state");
			phone = obs_data_get_string(d, "name");
			int proto = (int)obs_data_get_int(d, "proto");
			obs_data_release(d);
			if (app != "PACAM")
				return;
			if (proto != PROTO) {
				set_status(T("Status.Version"), true);
				nap(5000);
				return;
			}
			if (state == "ok") {
				streaming = true;
				if (!send_command(s, cur))
					return;
				set_status(std::string(T("Status.Connected")) + " " + phone, true);
			} else if (state == "waiting") {
				set_status(std::string(T("Status.Approve")) + " " + phone, true);
			} else {
				set_status(std::string(state == "busy" ? T("Status.Busy") : T("Status.Refused")) + " " +
						   phone,
					   true);
				nap(5000);
				return;
			}
			break;
		}
		case PT_FORMAT: {
			obs_data_t *d = obs_data_create_from_json(std::string(body.begin(), body.end()).c_str());
			if (!d)
				return;
			std::string c = obs_data_get_string(d, "codec");
			int w = (int)obs_data_get_int(d, "width"), hh = (int)obs_data_get_int(d, "height");
			int fps = (int)obs_data_get_int(d, "fps"), rot = (360 - (int)obs_data_get_int(d, "rotation")) % 360;
			// (OBS tourne dans le sens inverse des aiguilles d'une montre)
			int rate = (int)obs_data_get_int(d, "audioRate"), ch = (int)obs_data_get_int(d, "audioChannels");
			obs_data_release(d);
			if (rate >= 8000 && rate <= 192000)
				audio_rate = (uint32_t)rate;
			audio_channels = ch == 2 ? 2 : 1;
			if (rot != rotation) {
				obs_source_set_async_rotation(source, rot);
				rotation = rot;
			}
			if (!have_decoder || c != codec || w != fw || hh != fh) {
				codec = c;
				fw = w;
				fh = hh;
				have_decoder = dec.open(c, w, hh, cur.hw);
				need_key = true;
				if (!have_decoder)
					plog(LOG_ERROR, "décodeur %s indisponible", c.c_str());
				set_status(std::string(T("Status.Connected")) + " " + phone + " - " +
						   std::to_string(w) + "x" + std::to_string(hh) + ", " +
						   std::to_string(fps) + " i/s, " + (c == "hevc" ? "H.265" : "H.264"),
					   true);
			}
			break;
		}
		case PT_VIDEO: {
			if (!have_decoder || body.empty())
				break;
			bool key = h[3] & 1;
			bool ok = true;
			if (!need_key || key) {
				need_key = false;
				ok = dec.decode(body.data(), body.size(), pts,
						[this](const AVFrame *f) { output(f); });
			}
			if (!ok)
				need_key = true;
			if (need_key && last_rx - last_keyreq > 500000000ULL) {
				last_keyreq = last_rx;
				if (!send(s, PT_C_KEYFRAME))
					return;
			}
			break;
		}
		case PT_AUDIO: {
			if (!cur.mic || body.empty())
				break;
			obs_source_audio a{};
			a.data[0] = body.data();
			a.frames = (uint32_t)(body.size() / (2 * (size_t)audio_channels));
			a.speakers = audio_channels == 2 ? SPEAKERS_STEREO : SPEAKERS_MONO;
			a.format = AUDIO_FORMAT_16BIT;
			a.samples_per_sec = audio_rate;
			a.timestamp = (uint64_t)pts * 1000;
			obs_source_output_audio(source, &a);
			break;
		}
		default:
			break; // types futurs ignorés
		}
	}
}

void PacamSource::run()
{
	bool hotspot = false;
	while (!stop) {
		// Laisse finir la saisie de l'adresse avant d'essayer.
		uint32_t g;
		do {
			g = generation;
			nap(500);
		} while (!stop && g != generation);
		if (stop)
			break;
		Config c = config();
		bool want = c.mode == "hotspot";
		if (want != hotspot) {
			want ? hotspot_acquire() : hotspot_release();
			hotspot = want;
			obs_source_output_video(source, nullptr);
		}
		auto s = open_link(c);
		if (!s.ok()) {
			nap(1000);
			continue;
		}
		session(std::move(s), c);
		if (!stop)
			obs_source_output_video(source, nullptr);
	}
	if (hotspot)
		hotspot_release();
}

// ------------------------------------------------------------ Interface d'OBS

static Config read_config(obs_data_t *d)
{
	Config c;
	c.mode = obs_data_get_string(d, "mode");
	c.device = obs_data_get_string(d, "device");
	c.address = obs_data_get_string(d, "address");
	c.height = (int)obs_data_get_int(d, "height");
	c.fps = (int)obs_data_get_int(d, "fps");
	c.mbps = (int)obs_data_get_int(d, "mbps");
	c.codec = obs_data_get_string(d, "codec");
	c.torch = obs_data_get_bool(d, "torch");
	c.mic = obs_data_get_bool(d, "mic");
	c.hw = obs_data_get_bool(d, "hw");
	return c;
}

static void src_update(void *p, obs_data_t *d)
{
	auto s = (PacamSource *)p;
	{
		std::lock_guard<std::mutex> l(s->m);
		s->cfg = read_config(d);
	}
	obs_source_set_async_unbuffered(s->source, obs_data_get_bool(d, "low_latency"));
	s->generation++;
}

static void *src_create(obs_data_t *settings, obs_source_t *source)
{
	auto s = new PacamSource;
	s->source = source;
	src_update(s, settings);
	s->thread = std::thread([s] { s->run(); });
	return s;
}

static void src_destroy(void *p)
{
	auto s = (PacamSource *)p;
	s->stop = true;
	s->thread.join();
	delete s;
}

static void src_defaults(obs_data_t *d)
{
	obs_data_set_default_string(d, "mode", "usb");
	obs_data_set_default_string(d, "device", "");
	obs_data_set_default_string(d, "address", "");
	obs_data_set_default_string(d, "codec", "");
	obs_data_set_default_bool(d, "mic", true);
	obs_data_set_default_bool(d, "hw", true);
	obs_data_set_default_bool(d, "low_latency", false);
}

static bool mode_changed(obs_properties_t *props, obs_property_t *, obs_data_t *d)
{
	std::string mode = obs_data_get_string(d, "mode");
	auto show = [&](const char *n, bool v) { obs_property_set_visible(obs_properties_get(props, n), v); };
	show("device", mode == "usb");
	show("find_usb", mode == "usb");
	show("help_usb", mode == "usb");
	show("address", mode == "wifi");
	show("find_wifi", mode == "wifi");
	show("help_wifi", mode == "wifi");
	show("help_hotspot", mode == "hotspot");
	return true;
}

static void fill_usb(obs_property_t *p)
{
	std::atomic<bool> no{false};
	obs_property_list_clear(p);
	obs_property_list_add_string(p, T("Device.Auto"), "");
	for (auto &d : usb::list(no))
		obs_property_list_add_string(p, d.label.c_str(), d.id.c_str());
}

static bool find_usb(obs_properties_t *props, obs_property_t *, void *)
{
	fill_usb(obs_properties_get(props, "device"));
	return true;
}

static bool find_wifi(obs_properties_t *props, obs_property_t *, void *)
{
	auto p = obs_properties_get(props, "address");
	obs_property_list_clear(p);
	for (auto &ip : net::scan(PORT, 900))
		obs_property_list_add_string(p, ip.c_str(), ip.c_str());
	return true;
}

static obs_properties_t *src_properties(void *data)
{
	auto s = (PacamSource *)data;
	auto props = obs_properties_create();

	std::string status = T("Status.UsbWait");
	std::string saved_device;
	if (s) {
		std::lock_guard<std::mutex> l(s->m);
		if (!s->status.empty())
			status = s->status;
		saved_device = s->cfg.device;
	}
	obs_properties_add_text(props, "status", (std::string(T("Status")) + " " + status).c_str(), OBS_TEXT_INFO);

	auto mode = obs_properties_add_list(props, "mode", T("Mode"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(mode, T("Mode.Usb"), "usb");
	obs_property_list_add_string(mode, T("Mode.Hotspot"), "hotspot");
	obs_property_list_add_string(mode, T("Mode.Wifi"), "wifi");
	obs_property_set_modified_callback(mode, mode_changed);

	auto dev = obs_properties_add_list(props, "device", T("Device"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(dev, T("Device.Auto"), "");
	if (!saved_device.empty())
		obs_property_list_add_string(dev, saved_device.c_str(), saved_device.c_str());
	obs_properties_add_button(props, "find_usb", T("FindUsb"), find_usb);
	obs_properties_add_text(props, "help_usb", T("Help.Usb"), OBS_TEXT_INFO);

	obs_properties_add_list(props, "address", T("Address"), OBS_COMBO_TYPE_EDITABLE, OBS_COMBO_FORMAT_STRING);
	obs_properties_add_button(props, "find_wifi", T("FindWifi"), find_wifi);
	obs_properties_add_text(props, "help_wifi", T("Help.Wifi"), OBS_TEXT_INFO);

	std::string help = std::string(T("Help.Hotspot")) + "\n" + T("Network") + " " + g_ssid + "\n" + T("Password") +
			   " " + g_pass;
	obs_properties_add_text(props, "help_hotspot", help.c_str(), OBS_TEXT_INFO);

	auto res = obs_properties_add_list(props, "height", T("Resolution"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
	obs_property_list_add_int(res, T("OnPhone"), 0);
	obs_property_list_add_int(res, "720p", 720);
	obs_property_list_add_int(res, "1080p", 1080);
	obs_property_list_add_int(res, "1440p", 1440);
	obs_property_list_add_int(res, "4K (2160p)", 2160);

	auto fps = obs_properties_add_list(props, "fps", T("Fps"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
	obs_property_list_add_int(fps, T("OnPhone"), 0);
	for (int f : {24, 25, 30, 50, 60})
		obs_property_list_add_int(fps, std::to_string(f).c_str(), f);

	auto codec = obs_properties_add_list(props, "codec", T("Codec"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(codec, T("OnPhone"), "");
	obs_property_list_add_string(codec, "H.264", "h264");
	obs_property_list_add_string(codec, "H.265 (HEVC)", "hevc");

	auto br = obs_properties_add_int_slider(props, "mbps", T("Bitrate"), 0, 100, 1);
	obs_property_int_set_suffix(br, " Mbit/s");
	obs_property_set_long_description(br, T("Bitrate.Help"));

	obs_properties_add_bool(props, "mic", T("Mic"));
	obs_properties_add_bool(props, "torch", T("Torch"));
	obs_properties_add_bool(props, "low_latency", T("LowLatency"));
	obs_properties_add_bool(props, "hw", T("Hardware"));
	return props;
}

bool obs_module_load(void)
{
	net::init();
	load_identity();
#ifdef _WIN32
	if (char *adb = obs_module_file("adb/adb.exe")) {
		// CreateProcess demande un chemin complet
		char *abs = os_get_abs_path_ptr(adb);
		usb::set_adb_path(abs ? abs : adb);
		bfree(abs);
		bfree(adb);
	}
#endif
	static obs_source_info info{};
	info.id = "pacam_source";
	info.type = OBS_SOURCE_TYPE_INPUT;
	info.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO | OBS_SOURCE_DO_NOT_DUPLICATE;
	info.get_name = [](void *) { return T("SourceName"); };
	info.create = src_create;
	info.destroy = src_destroy;
	info.update = src_update;
	info.get_defaults = src_defaults;
	info.get_properties = src_properties;
	info.icon_type = OBS_ICON_TYPE_CAMERA;
	obs_register_source(&info);
	plog(LOG_INFO, "version %s chargée", PACAM_VERSION);
	return true;
}

void obs_module_unload(void)
{
	{
		std::lock_guard<std::mutex> l(g_hotspot_mutex);
		delete g_hotspot;
		g_hotspot = nullptr;
	}
	net::shutdown();
}

MODULE_EXPORT const char *obs_module_name(void)
{
	return "PACAM";
}

MODULE_EXPORT const char *obs_module_description(void)
{
	return T("Description");
}
