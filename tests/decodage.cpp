// Décode un flux brut avec le décodeur du plugin et affiche les accélérations disponibles.
#include "../plugin/src/decoder.hpp"
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
}
#include <cstdio>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

int main(int argc, char **argv)
{
	if (argc < 3)
		return 2;
	std::string codec = argv[1];
	auto c = avcodec_find_decoder(codec == "hevc" ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
	bool d3d = false;
	for (int i = 0; auto h = avcodec_get_hw_config(c, i); i++) {
		printf("%s : %s\n", codec.c_str(), av_hwdevice_get_type_name(h->device_type));
		d3d |= h->device_type == AV_HWDEVICE_TYPE_D3D11VA;
	}
	std::ifstream f(argv[2], std::ios::binary);
	std::vector<uint8_t> b((std::istreambuf_iterator<char>(f)), {});
	std::string aud = codec == "hevc" ? std::string("\0\0\0\1\x46\1", 6) : std::string("\0\0\0\1\x09", 5);
	std::string s(b.begin(), b.end());
	Decoder dec;
	bool hw = argc > 3;
	if (!dec.open(codec, 1280, 720, hw))
		return 3;
	int n = 0, sent = 0, fmt = -1;
	for (size_t p = s.find(aud); p != std::string::npos;) {
		size_t e = s.find(aud, p + 1);
		std::string au = s.substr(p, e == std::string::npos ? e : e - p);
		if (!dec.decode((const uint8_t *)au.data(), au.size(), sent * 33333, [&](const AVFrame *) { n++; }))
			return 4;
		sent++;
		p = e;
	}
	(void)fmt;
	printf("%d envoyées, %d décodées, carte graphique : %d\n", sent, n, dec.hardware());
#ifdef _WIN32
	if (!d3d)
		return 5;
#endif
	return sent > 0 && n >= sent - 2 ? 0 : 6;
}
