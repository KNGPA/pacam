#pragma once
#include <cstdint>
#include <functional>
#include <string>

struct AVFrame;

// Décode H.264 / HEVC, par la carte graphique quand c'est possible.
class Decoder {
public:
	~Decoder() { close(); }
	bool open(const std::string &codec, int width, int height, bool hardware);
	void close();
	// Faux si le décodeur a besoin d'une nouvelle image clé.
	bool decode(const uint8_t *data, size_t size, int64_t pts_us, const std::function<void(const AVFrame *)> &out);
	bool hardware() const { return hw_active_; }

private:
	struct AVCodecContext *ctx_ = nullptr;
	struct AVBufferRef *hwdev_ = nullptr;
	struct AVPacket *pkt_ = nullptr;
	AVFrame *frame_ = nullptr;
	AVFrame *sw_ = nullptr;
	bool hw_active_ = false;
};
