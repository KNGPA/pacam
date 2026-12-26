#include "net.hpp"
#include <algorithm>
#include <chrono>
#include <cstring>
#include <set>

#ifdef _WIN32
#include <iphlpapi.h>
#define poll WSAPoll
static int last_err() { return WSAGetLastError(); }
static bool would_block(int e) { return e == WSAEWOULDBLOCK || e == WSAEINPROGRESS; }
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
static int last_err() { return errno; }
static bool would_block(int e) { return e == EAGAIN || e == EWOULDBLOCK || e == EINPROGRESS || e == EINTR; }
#endif

namespace net {

using clk = std::chrono::steady_clock;

static int left_ms(clk::time_point end)
{
	auto d = std::chrono::duration_cast<std::chrono::milliseconds>(end - clk::now()).count();
	return d > 0 ? (int)d : 0;
}

void Socket::close()
{
	if (s == INVALID_SOCKET)
		return;
#ifdef _WIN32
	closesocket(s);
#else
	::close(s);
#endif
	s = INVALID_SOCKET;
}

Socket &Socket::operator=(Socket &&o) noexcept
{
	if (this != &o) {
		close();
		s = o.s;
		o.s = INVALID_SOCKET;
	}
	return *this;
}

void init()
{
#ifdef _WIN32
	WSADATA d;
	WSAStartup(MAKEWORD(2, 2), &d);
#endif
}

void shutdown()
{
#ifdef _WIN32
	WSACleanup();
#endif
}

static void set_nonblocking(sock_t s)
{
#ifdef _WIN32
	u_long on = 1;
	ioctlsocket(s, FIONBIO, &on);
#else
	fcntl(s, F_SETFL, fcntl(s, F_GETFL, 0) | O_NONBLOCK);
#endif
}

static int sock_error(sock_t s)
{
	int err = 0;
	socklen_t l = sizeof(err);
	if (getsockopt(s, SOL_SOCKET, SO_ERROR, (char *)&err, &l) != 0)
		return -1;
	return err;
}

Socket connect(const std::string &host, uint16_t port, int timeout_ms)
{
	addrinfo hints{}, *res = nullptr;
	hints.ai_family = AF_INET;
	hints.ai_socktype = SOCK_STREAM;
	if (getaddrinfo(host.c_str(), std::to_string(port).c_str(), &hints, &res) != 0 || !res)
		return {};
	Socket s(::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
	if (!s.ok()) {
		freeaddrinfo(res);
		return {};
	}
	set_nonblocking(s.s);
	int one = 1;
	setsockopt(s.s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof(one));
	int buf = 2 * 1024 * 1024;
	setsockopt(s.s, SOL_SOCKET, SO_RCVBUF, (const char *)&buf, sizeof(buf));
	int r = ::connect(s.s, res->ai_addr, (int)res->ai_addrlen);
	freeaddrinfo(res);
	if (r != 0) {
		if (!would_block(last_err()))
			return {};
		pollfd p{};
		p.fd = s.s;
		p.events = POLLOUT;
		if (poll(&p, 1, timeout_ms) <= 0 || sock_error(s.s) != 0)
			return {};
	}
	return s;
}

int wait_readable(Socket &s, int timeout_ms)
{
	pollfd p{};
	p.fd = s.s;
	p.events = POLLIN;
	int r = poll(&p, 1, timeout_ms);
	if (r < 0)
		return would_block(last_err()) ? 0 : -1;
	return r > 0 ? 1 : 0;
}

bool send_all(Socket &s, const void *data, size_t len, int timeout_ms, const std::atomic<bool> &stop)
{
	auto p = (const char *)data;
	auto end = clk::now() + std::chrono::milliseconds(timeout_ms);
#ifdef _WIN32
	const int flags = 0;
#else
	const int flags = MSG_NOSIGNAL;
#endif
	while (len) {
		if (stop)
			return false;
		auto n = ::send(s.s, p, (int)std::min(len, (size_t)1 << 20), flags);
		if (n > 0) {
			p += n;
			len -= (size_t)n;
			continue;
		}
		if (n < 0 && !would_block(last_err()))
			return false;
		int l = left_ms(end);
		if (!l)
			return false;
		pollfd f{};
		f.fd = s.s;
		f.events = POLLOUT;
		poll(&f, 1, std::min(l, 100));
	}
	return true;
}

bool recv_all(Socket &s, void *data, size_t len, int timeout_ms, const std::atomic<bool> &stop)
{
	auto p = (char *)data;
	auto end = clk::now() + std::chrono::milliseconds(timeout_ms);
	while (len) {
		if (stop)
			return false;
		auto n = ::recv(s.s, p, (int)std::min(len, (size_t)1 << 20), 0);
		if (n > 0) {
			p += n;
			len -= (size_t)n;
			end = clk::now() + std::chrono::milliseconds(timeout_ms);
			continue;
		}
		if (n == 0 || !would_block(last_err()))
			return false;
		int l = left_ms(end);
		if (!l)
			return false;
		if (wait_readable(s, std::min(l, 100)) < 0)
			return false;
	}
	return true;
}

// Adresses IPv4 du PC (ordre hôte)
static std::vector<uint32_t> local_addresses()
{
	std::vector<uint32_t> out;
#ifdef _WIN32
	ULONG size = 32 * 1024;
	std::vector<char> buf(size);
	auto a = (IP_ADAPTER_ADDRESSES *)buf.data();
	ULONG flags = GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
	ULONG r = GetAdaptersAddresses(AF_INET, flags, nullptr, a, &size);
	if (r == ERROR_BUFFER_OVERFLOW) {
		buf.resize(size);
		a = (IP_ADAPTER_ADDRESSES *)buf.data();
		r = GetAdaptersAddresses(AF_INET, flags, nullptr, a, &size);
	}
	if (r != NO_ERROR)
		return out;
	for (; a; a = a->Next) {
		if (a->OperStatus != IfOperStatusUp || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK)
			continue;
		for (auto u = a->FirstUnicastAddress; u; u = u->Next)
			out.push_back(ntohl(((sockaddr_in *)u->Address.lpSockaddr)->sin_addr.s_addr));
	}
#else
	ifaddrs *ifs = nullptr;
	if (getifaddrs(&ifs) != 0)
		return out;
	for (auto i = ifs; i; i = i->ifa_next)
		if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET && !(i->ifa_flags & IFF_LOOPBACK) &&
		    (i->ifa_flags & IFF_UP))
			out.push_back(ntohl(((sockaddr_in *)i->ifa_addr)->sin_addr.s_addr));
	freeifaddrs(ifs);
#endif
	return out;
}

static std::string ip_str(uint32_t ip)
{
	return std::to_string(ip >> 24) + "." + std::to_string((ip >> 16) & 255) + "." +
	       std::to_string((ip >> 8) & 255) + "." + std::to_string(ip & 255);
}

static bool is_private(uint32_t ip)
{
	return (ip >> 24) == 10 || (ip >> 20) == 0xAC1 || (ip >> 16) == 0xC0A8;
}

std::vector<std::string> scan(uint16_t port, int timeout_ms, const std::string &only_prefix)
{
	std::set<uint32_t> nets, mine;
	for (uint32_t ip : local_addresses()) {
		mine.insert(ip);
		if (is_private(ip) && ip_str(ip).rfind(only_prefix, 0) == 0)
			nets.insert(ip & 0xFFFFFF00u);
	}
	std::vector<std::string> found;
	for (uint32_t n : nets) {
		std::vector<Socket> socks;
		std::vector<pollfd> fds;
		std::vector<uint32_t> ips;
		for (uint32_t h = 1; h < 255; h++) {
			if (mine.count(n | h))
				continue;
			Socket s(::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP));
			if (!s.ok())
				break;
			set_nonblocking(s.s);
			sockaddr_in a{};
			a.sin_family = AF_INET;
			a.sin_port = htons(port);
			a.sin_addr.s_addr = htonl(n | h);
			if (::connect(s.s, (sockaddr *)&a, sizeof(a)) != 0 && !would_block(last_err()))
				continue;
			pollfd p{};
			p.fd = s.s;
			p.events = POLLOUT;
			fds.push_back(p);
			ips.push_back(n | h);
			socks.push_back(std::move(s));
		}
		auto end = clk::now() + std::chrono::milliseconds(timeout_ms);
		size_t pending = fds.size();
		while (pending) {
			int l = left_ms(end);
			if (!l || poll(fds.data(), (unsigned)fds.size(), l) <= 0)
				break;
			for (size_t i = 0; i < fds.size(); i++) {
				if (!fds[i].revents)
					continue;
				if ((fds[i].revents & POLLOUT) && sock_error(socks[i].s) == 0)
					found.push_back(ip_str(ips[i]));
				// Retire proprement ce socket de la liste
				fds.erase(fds.begin() + (long)i);
				ips.erase(ips.begin() + (long)i);
				socks.erase(socks.begin() + (long)i);
				i--;
				pending--;
			}
		}
	}
	return found;
}

} // namespace net
