#include "decoder.hpp"
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
}
#include <cstring>

static enum AVPixelFormat pick_format(AVCodecContext *, const enum AVPixelFormat *fmts)
{
	for (auto f = fmts; *f != AV_PIX_FMT_NONE; f++)
		if (*f == AV_PIX_FMT_D3D11)
			return *f;
	// Sinon, le premier format logiciel proposé
	for (auto f = fmts; *f != AV_PIX_FMT_NONE; f++)
		if (*f == AV_PIX_FMT_YUV420P || *f == AV_PIX_FMT_YUVJ420P || *f == AV_PIX_FMT_NV12)
			return *f;
	return AV_PIX_FMT_NONE;
}

bool Decoder::open(const std::string &codec, int width, int height, bool hardware)
{
	close();
	auto c = avcodec_find_decoder(codec == "hevc" ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
	if (!c)
		return false;
	ctx_ = avcodec_alloc_context3(c);
	pkt_ = av_packet_alloc();
	frame_ = av_frame_alloc();
	sw_ = av_frame_alloc();
	if (!ctx_ || !pkt_ || !frame_ || !sw_)
		return false;
	ctx_->width = width;
	ctx_->height = height;
	ctx_->flags |= AV_CODEC_FLAG_LOW_DELAY;
	ctx_->pkt_timebase = {1, 1000000};
	ctx_->thread_count = 0;
	// Le découpage par images ajoute du retard : seulement pour la 4K sans carte graphique.
	ctx_->thread_type = FF_THREAD_SLICE;
#ifdef _WIN32
	if (hardware && av_hwdevice_ctx_create(&hwdev_, AV_HWDEVICE_TYPE_D3D11VA, nullptr, nullptr, 0) == 0) {
		ctx_->hw_device_ctx = av_buffer_ref(hwdev_);
		ctx_->get_format = pick_format;
	}
#else
	(void)hardware;
	(void)pick_format;
#endif
	if (!hwdev_ && (int64_t)width * height > 1920 * 1088)
		ctx_->thread_type = FF_THREAD_FRAME | FF_THREAD_SLICE;
	return avcodec_open2(ctx_, c, nullptr) == 0;
}

void Decoder::close()
{
	avcodec_free_context(&ctx_);
	av_buffer_unref(&hwdev_);
	av_packet_free(&pkt_);
	av_frame_free(&frame_);
	av_frame_free(&sw_);
	hw_active_ = false;
}

bool Decoder::decode(const uint8_t *data, size_t size, int64_t pts_us,
		     const std::function<void(const AVFrame *)> &out)
{
	if (!ctx_ || av_new_packet(pkt_, (int)size) < 0) // ajoute le remplissage exigé par FFmpeg
		return false;
	memcpy(pkt_->data, data, size);
	pkt_->pts = pkt_->dts = pts_us;
	int r = avcodec_send_packet(ctx_, pkt_);
	av_packet_unref(pkt_);
	if (r < 0 && r != AVERROR(EAGAIN))
		return false;
	while ((r = avcodec_receive_frame(ctx_, frame_)) == 0) {
		if (frame_->hw_frames_ctx) {
			hw_active_ = true;
			av_frame_unref(sw_);
			if (av_hwframe_transfer_data(sw_, frame_, 0) == 0) {
				av_frame_copy_props(sw_, frame_);
				out(sw_);
			}
		} else {
			out(frame_);
		}
		av_frame_unref(frame_);
	}
	return r == AVERROR(EAGAIN) || r == AVERROR_EOF;
}
