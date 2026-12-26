#pragma once
#include <memory>
#include <string>

// Petit Wi-Fi privé créé par le PC (Wi-Fi Direct, mode compatible). Aucun accès Internet requis.
class Hotspot {
public:
	enum class State { Off, Starting, Ready, Failed };
	Hotspot();
	~Hotspot();
	void start(const std::string &ssid, const std::string &password);
	void stop();
	State state() const;
	std::string error() const;

private:
	struct Impl;
	std::unique_ptr<Impl> impl_;
};
