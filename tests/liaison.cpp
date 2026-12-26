// Essaie le réseau et le câble (adb, service Apple) contre le faux téléphone, sans OBS.
#include "../plugin/src/hotspot.hpp"
#include "../plugin/src/usb.hpp"
#include <chrono>
#include <cstdio>
#include <cstring>
#include <thread>

static std::atomic<bool> no{false};

static bool hello(net::Socket s, const char *what)
{
	const char body[] = "{\"app\":\"PACAM\",\"proto\":1,\"id\":\"t\",\"source\":\"t\",\"name\":\"t\"}";
	std::string p("PC\x10\0\0\0\0\0\0\0\0\0\0\0\0\0", 16);
	p[7] = (char)(sizeof(body) - 1);
	p += body;
	uint8_t h[16];
	int video = 0;
	if (s.ok() && net::send_all(s, p.data(), p.size(), 2000, no))
		while (video < 60 && net::recv_all(s, h, 16, 4000, no) && h[0] == 'P') {
			std::string b((size_t)h[4] << 24 | h[5] << 16 | h[6] << 8 | h[7], 0);
			if (!net::recv_all(s, b.data(), b.size(), 4000, no))
				break;
			video += h[2] == 3;
		}
	printf("%s : %d images\n", what, video);
	return video == 60;
}

int main(int argc, char **argv)
{
	net::init();
	bool ok = hello(net::connect("127.0.0.1", 5757, 2000), "adresse");
	for (auto &d : usb::list(no))
		printf("appareil : %s (%s)\n", d.label.c_str(), d.id.c_str());
	ok &= hello(usb::open("android:ABC123", 5757, no), "cable Android");
	if (argc > 1 && !strcmp(argv[1], "iphone"))
		ok &= hello(usb::open("iphone:00008020-XR", 5757, no), "cable iPhone");
	auto f = net::scan(5757, 700);
	printf("recherche : %d\n", (int)f.size());
	auto t = net::connect("127.0.0.1", 5799, 500);
	printf("port ferme : %s\n", t.ok() ? "ouvert ?!" : "refus normal");
	ok &= !t.ok();
	{
		Hotspot h;
		h.start("PACAM-test", "motdepasse123");
		std::this_thread::sleep_for(std::chrono::seconds(3));
		printf("reseau QR : etat %d %s\n", (int)h.state(), h.error().c_str());
	}
	printf(ok ? "RESULTAT: OK\n" : "RESULTAT: ECHEC\n");
	return ok ? 0 : 1;
}
