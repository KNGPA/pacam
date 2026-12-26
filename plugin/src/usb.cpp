#include "usb.hpp"
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <sstream>

#ifdef _WIN32
#include <windows.h>
#endif

namespace usb {

static std::mutex g_mutex;
static std::string g_adb_path;

void set_adb_path(const std::string &p)
{
	std::lock_guard<std::mutex> l(g_mutex);
	g_adb_path = p;
}

// ------------------------------------------------------------------ Android

#ifdef _WIN32
static std::wstring widen(const std::string &s)
{
	int n = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
	if (n <= 0)
		return {};
	std::wstring w((size_t)n, 0);
	MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, w.data(), n);
	w.resize((size_t)n - 1);
	return w;
}

static void start_adb_server()
{
	static ULONGLONG last = 0;
	std::wstring exe;
	{
		std::lock_guard<std::mutex> l(g_mutex);
		if (last && GetTickCount64() - last < 15000)
			return;
		last = GetTickCount64();
		exe = widen(g_adb_path);
	}
	// Un adb déjà installé (Android Studio) est préféré, pour éviter deux versions en conflit.
	wchar_t local[MAX_PATH];
	DWORD n = GetEnvironmentVariableW(L"LOCALAPPDATA", local, MAX_PATH);
	if (n && n < MAX_PATH) {
		std::wstring sdk = std::wstring(local) + L"\\Android\\Sdk\\platform-tools\\adb.exe";
		if (GetFileAttributesW(sdk.c_str()) != INVALID_FILE_ATTRIBUTES)
			exe = sdk;
	}
	if (exe.empty() || GetFileAttributesW(exe.c_str()) == INVALID_FILE_ATTRIBUTES)
		return;
	std::wstring cmd = L"\"" + exe + L"\" start-server";
	STARTUPINFOW si{};
	si.cb = sizeof(si);
	PROCESS_INFORMATION pi{};
	if (CreateProcessW(exe.c_str(), cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si,
			   &pi)) {
		WaitForSingleObject(pi.hProcess, 6000);
		CloseHandle(pi.hThread);
		CloseHandle(pi.hProcess);
	}
}
#else
static void start_adb_server() {}
#endif

static bool adb_request(net::Socket &s, const std::string &req, const std::atomic<bool> &stop)
{
	char head[5];
	snprintf(head, sizeof(head), "%04x", (unsigned)req.size());
	std::string msg = std::string(head, 4) + req;
	char st[4];
	return net::send_all(s, msg.data(), msg.size(), 2000, stop) && net::recv_all(s, st, 4, 3000, stop) &&
	       memcmp(st, "OKAY", 4) == 0;
}

static net::Socket adb_connect(bool may_start)
{
	auto s = net::connect("127.0.0.1", 5037, 400);
	if (!s.ok() && may_start) {
		start_adb_server();
		s = net::connect("127.0.0.1", 5037, 400);
	}
	return s;
}

static std::vector<Device> list_android(const std::atomic<bool> &stop)
{
	std::vector<Device> out;
	auto s = adb_connect(true);
	char len[5] = {0};
	if (!s.ok() || !adb_request(s, "host:devices-l", stop) || !net::recv_all(s, len, 4, 2000, stop))
		return out;
	size_t n = strtoul(len, nullptr, 16);
	std::string body(n, 0);
	if (n && !net::recv_all(s, body.data(), n, 2000, stop))
		return out;
	std::istringstream lines(body);
	for (std::string line; std::getline(lines, line);) {
		std::istringstream w(line);
		std::string serial, state, kv, model;
		w >> serial >> state;
		while (w >> kv)
			if (kv.rfind("model:", 0) == 0)
				model = kv.substr(6);
		if (serial.empty())
			continue;
		for (char &c : model)
			if (c == '_')
				c = ' ';
		if (state == "device")
			out.push_back({"android:" + serial, "Android - " + (model.empty() ? serial : model)});
		else if (state == "unauthorized")
			out.push_back({"android:" + serial, "Android - " + serial + " (accepter le débogage USB)"});
	}
	return out;
}

static net::Socket open_android(const std::string &serial, uint16_t port, const std::atomic<bool> &stop)
{
	auto s = adb_connect(false);
	if (s.ok() && adb_request(s, "host:transport:" + serial, stop) &&
	    adb_request(s, "tcp:" + std::to_string(port), stop))
		return s;
	return {};
}

// ------------------------------------------------------------------- iPhone

static void put32le(std::string &b, uint32_t v)
{
	for (int i = 0; i < 4; i++)
		b.push_back((char)(v >> (8 * i)));
}

static net::Socket mux_connect()
{
#ifdef _WIN32
	return net::connect("127.0.0.1", 27015, 400);
#else
	// Pour les essais sous Linux : usbmuxd simulé sur un port TCP.
	const char *p = getenv("PACAM_USBMUX_PORT");
	return p ? net::connect("127.0.0.1", (uint16_t)atoi(p), 400) : net::Socket();
#endif
}

static bool mux_exchange(net::Socket &s, const std::string &fields, std::string &reply, const std::atomic<bool> &stop)
{
	std::string xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
			  "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
			  "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
			  "<plist version=\"1.0\"><dict>"
			  "<key>ClientVersionString</key><string>PACAM</string>"
			  "<key>ProgName</key><string>PACAM</string>"
			  "<key>kLibUSBMuxVersion</key><integer>3</integer>" +
			  fields + "</dict></plist>";
	std::string msg;
	put32le(msg, (uint32_t)xml.size() + 16);
	put32le(msg, 1); // version : plist
	put32le(msg, 8); // type : plist
	put32le(msg, 1); // numéro
	msg += xml;
	uint8_t h[16];
	if (!net::send_all(s, msg.data(), msg.size(), 2000, stop) || !net::recv_all(s, h, 16, 3000, stop))
		return false;
	uint32_t len = (uint32_t)h[0] | (uint32_t)h[1] << 8 | (uint32_t)h[2] << 16 | (uint32_t)h[3] << 24;
	if (len < 16 || len > (1u << 20))
		return false;
	reply.assign(len - 16, 0);
	return reply.empty() || net::recv_all(s, reply.data(), reply.size(), 3000, stop);
}

static std::string plist_value(const std::string &x, const std::string &key, size_t from, size_t to, size_t *at = nullptr)
{
	size_t k = x.find("<key>" + key + "</key>", from);
	if (k == std::string::npos || k >= to)
		return {};
	size_t a = x.find('<', k + key.size() + 11);
	if (a == std::string::npos)
		return {};
	size_t b = x.find('>', a), c = x.find('<', b);
	if (b == std::string::npos || c == std::string::npos)
		return {};
	if (at)
		*at = c;
	return x.substr(b + 1, c - b - 1);
}

std::vector<std::pair<int, std::string>> parse_usbmux_devices(const std::string &x)
{
	std::vector<std::pair<int, std::string>> out;
	const std::string mark = "<key>Properties</key>";
	for (size_t p = x.find(mark); p != std::string::npos;) {
		size_t next = x.find(mark, p + 1);
		size_t end = next == std::string::npos ? x.size() : next;
		// Un iPhone apparaît aussi en « Network » quand la synchro Wi-Fi est active : câble seulement.
		if (plist_value(x, "ConnectionType", p, end) == "USB") {
			std::string id = plist_value(x, "DeviceID", p, end);
			if (!id.empty())
				out.emplace_back(atoi(id.c_str()), plist_value(x, "SerialNumber", p, end));
		}
		p = next;
	}
	return out;
}

static std::vector<Device> list_iphone(const std::atomic<bool> &stop)
{
	std::vector<Device> out;
	auto s = mux_connect();
	std::string r;
	if (!s.ok() || !mux_exchange(s, "<key>MessageType</key><string>ListDevices</string>", r, stop))
		return out;
	for (auto &d : parse_usbmux_devices(r)) {
		std::string tail = d.second.size() > 4 ? d.second.substr(d.second.size() - 4) : d.second;
		out.push_back({"iphone:" + d.second, "iPhone / iPad (" + tail + ")"});
	}
	return out;
}

static net::Socket open_iphone(const std::string &serial, uint16_t port, const std::atomic<bool> &stop)
{
	int device = -1;
	{
		auto s = mux_connect();
		std::string r;
		if (!s.ok() || !mux_exchange(s, "<key>MessageType</key><string>ListDevices</string>", r, stop))
			return {};
		for (auto &d : parse_usbmux_devices(r))
			if (d.second == serial)
				device = d.first;
	}
	if (device < 0)
		return {};
	auto s = mux_connect();
	if (!s.ok())
		return {};
	unsigned swapped = (unsigned)((port & 0xFF) << 8 | port >> 8); // attendu en ordre réseau
	std::string r;
	if (!mux_exchange(s,
			  "<key>MessageType</key><string>Connect</string><key>DeviceID</key><integer>" +
				  std::to_string(device) + "</integer><key>PortNumber</key><integer>" +
				  std::to_string(swapped) + "</integer>",
			  r, stop))
		return {};
	return plist_value(r, "Number", 0, r.size()) == "0" ? std::move(s) : net::Socket();
}

// ------------------------------------------------------------------- Commun

std::vector<Device> list(const std::atomic<bool> &stop)
{
	auto out = list_iphone(stop);
	for (auto &d : list_android(stop))
		out.push_back(d);
	return out;
}

static net::Socket open_one(const std::string &id, uint16_t port, const std::atomic<bool> &stop)
{
	if (id.rfind("android:", 0) == 0)
		return open_android(id.substr(8), port, stop);
	if (id.rfind("iphone:", 0) == 0)
		return open_iphone(id.substr(7), port, stop);
	return {};
}

net::Socket open(const std::string &id, uint16_t port, const std::atomic<bool> &stop)
{
	if (!id.empty()) {
		if (id.rfind("android:", 0) == 0)
			adb_connect(true);
		return open_one(id, port, stop);
	}
	for (auto &d : list(stop)) {
		if (stop)
			break;
		auto s = open_one(d.id, port, stop);
		if (s.ok())
			return s;
	}
	return {};
}

} // namespace usb
