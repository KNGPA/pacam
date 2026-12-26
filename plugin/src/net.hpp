#pragma once
// Petite couche réseau commune à Windows et Linux.
#include <atomic>
#include <cstdint>
#include <string>
#include <vector>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
using sock_t = SOCKET;
#else
using sock_t = int;
#define INVALID_SOCKET (-1)
#endif

namespace net {

struct Socket {
	sock_t s = INVALID_SOCKET;
	Socket() = default;
	explicit Socket(sock_t v) : s(v) {}
	Socket(Socket &&o) noexcept : s(o.s) { o.s = INVALID_SOCKET; }
	Socket &operator=(Socket &&o) noexcept;
	Socket(const Socket &) = delete;
	Socket &operator=(const Socket &) = delete;
	~Socket() { close(); }
	bool ok() const { return s != INVALID_SOCKET; }
	void close();
};

void init();
void shutdown();

Socket connect(const std::string &host, uint16_t port, int timeout_ms);

// true si tous les octets sont passés avant l'échéance et sans demande d'arrêt.
bool send_all(Socket &s, const void *data, size_t len, int timeout_ms, const std::atomic<bool> &stop);
bool recv_all(Socket &s, void *data, size_t len, int timeout_ms, const std::atomic<bool> &stop);
// 1 : données prêtes, 0 : rien, -1 : erreur
int wait_readable(Socket &s, int timeout_ms);

// Cherche les appareils qui écoutent sur `port` dans les réseaux locaux du PC.
std::vector<std::string> scan(uint16_t port, int timeout_ms, const std::string &only_prefix = "");

} // namespace net
