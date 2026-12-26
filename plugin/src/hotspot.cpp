#include "hotspot.hpp"
#include <atomic>
#include <mutex>

#ifdef _WIN32
#include <winrt/Windows.Devices.Enumeration.h>
#include <winrt/Windows.Devices.WiFiDirect.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Security.Credentials.h>
#include <condition_variable>
#include <thread>
#include <vector>

using namespace winrt;
using namespace winrt::Windows::Devices::WiFiDirect;
using namespace winrt::Windows::Security::Credentials;

// Partagé avec les rappels WinRT, qui peuvent arriver après la destruction du Hotspot.
struct Shared {
	std::atomic<Hotspot::State> state{Hotspot::State::Off};
	std::mutex m;
	std::condition_variable cv;
	bool quit = false;
	std::string error;
	std::vector<WiFiDirectDevice> devices; // garde les téléphones connectés

	void fail(const std::string &e)
	{
		std::lock_guard<std::mutex> l(m);
		error = e;
		state = Hotspot::State::Failed;
	}
};

struct Hotspot::Impl {
	std::shared_ptr<Shared> sh = std::make_shared<Shared>();
	std::thread th;
};

static fire_and_forget accept_phone(std::shared_ptr<Shared> sh, WiFiDirectConnectionRequest req)
{
	try {
		auto dev = co_await WiFiDirectDevice::FromIdAsync(req.DeviceInformation().Id());
		std::lock_guard<std::mutex> l(sh->m);
		if (dev && !sh->quit)
			sh->devices.push_back(dev);
	} catch (...) {
		// Le téléphone réessaiera de lui-même.
	}
}

static void run(std::shared_ptr<Shared> sh, std::wstring ssid, std::wstring pass)
{
	try {
		init_apartment(apartment_type::multi_threaded);
	} catch (...) {
	}
	try {
		WiFiDirectConnectionListener listener;
		auto t1 = listener.ConnectionRequested([sh](auto &&, auto &&args) {
			try {
				accept_phone(sh, args.GetConnectionRequest());
			} catch (...) {
			}
		});
		WiFiDirectAdvertisementPublisher pub;
		auto adv = pub.Advertisement();
		adv.IsAutonomousGroupOwnerEnabled(true);
		adv.LegacySettings().IsEnabled(true);
		adv.LegacySettings().Ssid(ssid);
		PasswordCredential cred;
		cred.Password(pass);
		adv.LegacySettings().Passphrase(cred);
		auto t2 = pub.StatusChanged([sh](auto &&, WiFiDirectAdvertisementPublisherStatusChangedEventArgs a) {
			if (a.Status() == WiFiDirectAdvertisementPublisherStatus::Started)
				sh->state = Hotspot::State::Ready;
			else if (a.Status() == WiFiDirectAdvertisementPublisherStatus::Aborted)
				sh->fail(a.Error() == WiFiDirectError::RadioNotAvailable
						 ? "Le Wi-Fi du PC est désactivé, ou sa carte n'accepte pas ce mode."
						 : "Windows a refusé de créer le réseau.");
		});
		pub.Start();
		{
			std::unique_lock<std::mutex> l(sh->m);
			sh->cv.wait(l, [&] { return sh->quit; });
		}
		pub.StatusChanged(t2);
		listener.ConnectionRequested(t1);
		pub.Stop();
		std::vector<WiFiDirectDevice> devs;
		{
			std::lock_guard<std::mutex> l(sh->m);
			devs.swap(sh->devices);
		}
	} catch (hresult_error const &e) {
		sh->fail("Réseau impossible à créer : " + to_string(e.message()));
	} catch (...) {
		sh->fail("Réseau impossible à créer.");
	}
}

Hotspot::Hotspot() : impl_(new Impl) {}
Hotspot::~Hotspot()
{
	stop();
}

void Hotspot::start(const std::string &ssid, const std::string &pass)
{
	stop();
	impl_->sh = std::make_shared<Shared>();
	impl_->sh->state = State::Starting;
	impl_->th = std::thread(run, impl_->sh, std::wstring(ssid.begin(), ssid.end()),
				std::wstring(pass.begin(), pass.end()));
}

void Hotspot::stop()
{
	if (!impl_->th.joinable())
		return;
	{
		std::lock_guard<std::mutex> l(impl_->sh->m);
		impl_->sh->quit = true;
	}
	impl_->sh->cv.notify_all();
	impl_->th.join();
	impl_->sh->state = State::Off;
}

Hotspot::State Hotspot::state() const
{
	return impl_->sh->state;
}

std::string Hotspot::error() const
{
	std::lock_guard<std::mutex> l(impl_->sh->m);
	return impl_->sh->error;
}

#else
// Hors Windows : réseau simulé, pour essayer l'affichage du QR code.
struct Hotspot::Impl {
	std::atomic<State> state{State::Off};
};
Hotspot::Hotspot() : impl_(new Impl) {}
Hotspot::~Hotspot() = default;
void Hotspot::start(const std::string &, const std::string &)
{
	impl_->state = State::Ready;
}
void Hotspot::stop()
{
	impl_->state = State::Off;
}
Hotspot::State Hotspot::state() const
{
	return impl_->state;
}
std::string Hotspot::error() const
{
	return {};
}
#endif
