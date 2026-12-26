// Charge pacam.dll dans le vrai obs.dll, crée la source et attend la connexion au faux téléphone.
// usage : hote_obs <pacam.dll> <dossier data> <réglages JSON> <texte attendu dans le journal>
#include <obs.h>
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <thread>

static std::atomic<bool> g_seen{false};
static const char *g_want = "";

static void on_log(int, const char *fmt, va_list args, void *)
{
	char b[4096];
	vsnprintf(b, sizeof(b), fmt, args);
	printf("%s\n", b);
	fflush(stdout);
	if (strstr(b, "[PACAM]") && strstr(b, g_want))
		g_seen = true;
}

int main(int argc, char **argv)
{
	if (argc < 5)
		return 2;
	g_want = argv[4];
	base_set_log_handler(on_log, nullptr);
	if (!obs_startup("fr-FR", nullptr, nullptr))
		return 3;
	printf("OBS %s\n", obs_get_version_string());
	obs_module_t *m = nullptr;
	int r = obs_open_module(&m, argv[1], argv[2]);
	if (r != 0 || !obs_init_module(m)) {
		printf("chargement impossible : %d\n", r);
		return 4;
	}
	printf("source : %s\n", obs_source_get_display_name("pacam_source"));
	obs_data_t *d = obs_data_create_from_json(argv[3]);
	obs_source_t *s = obs_source_create("pacam_source", "essai", d, nullptr);
	obs_data_release(d);
	if (!s)
		return 5;
	obs_properties_t *p = obs_source_properties(s);
	int n = 0;
	for (obs_property_t *q = obs_properties_first(p); q; obs_property_next(&q))
		n++;
	printf("%d réglages\n", n);
	obs_properties_destroy(p);
	for (int i = 0; i < 200 && !g_seen; i++)
		std::this_thread::sleep_for(std::chrono::milliseconds(100));
	std::this_thread::sleep_for(std::chrono::seconds(3));
	obs_source_release(s);
	std::this_thread::sleep_for(std::chrono::seconds(1));
	obs_shutdown();
	printf(g_seen ? "RESULTAT: OK\n" : "RESULTAT: ECHEC\n");
	return g_seen ? 0 : 1;
}
