#pragma once
// Accès au téléphone par le câble : adb pour Android, service Apple (usbmux) pour iPhone.
#include "net.hpp"
#include <string>
#include <vector>

namespace usb {

struct Device {
	std::string id;    // "android:<série>" ou "iphone:<numéro>"
	std::string label; // nom affiché
};

std::vector<Device> list(const std::atomic<bool> &stop);
// id vide : premier appareil qui répond.
net::Socket open(const std::string &id, uint16_t port, const std::atomic<bool> &stop);

// Lecture minimale d'une liste usbmux, exposée pour les tests.
std::vector<std::pair<int, std::string>> parse_usbmux_devices(const std::string &plist);

void set_adb_path(const std::string &path);

} // namespace usb
