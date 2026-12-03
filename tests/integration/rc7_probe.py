"""Minecraft 1.21.1 login and AutoModpack rc.7 protocol checks for a loopback fixture."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.client import HTTPResponse
from io import BytesIO
import ipaddress
import json
from pathlib import Path
import socket
import ssl
import struct
import uuid
import zlib


def varint(value):
    value &= 0xFFFFFFFF
    encoded = bytearray()
    while value > 0x7F:
        encoded.append((value & 0x7F) | 0x80)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def read_exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError("Connection closed before the expected bytes arrived")
    return data


def read_varint(stream):
    result = 0
    for shift in range(0, 35, 7):
        value = read_exact(stream, 1)[0]
        result |= (value & 0x7F) << shift
        if not value & 0x80:
            return result
    raise ValueError("VarInt too large")


def mc_string(value):
    data = value.encode("utf-8")
    return varint(len(data)) + data


def read_mc_string(stream):
    return read_exact(stream, read_varint(stream)).decode("utf-8")


def send_packet(sock, packet_id, payload=b"", compression=None):
    packet = varint(packet_id) + payload
    if compression is not None:
        if len(packet) >= compression:
            packet = varint(len(packet)) + zlib.compress(packet)
        else:
            packet = b"\0" + packet
    sock.sendall(varint(len(packet)) + packet)


def read_packet(stream, compression=None):
    length = read_varint(stream)
    if length > 2_097_152:
        raise ValueError("Unexpected Minecraft packet length")
    packet = BytesIO(read_exact(stream, length))
    if compression is not None and read_varint(packet):
        packet = BytesIO(zlib.decompress(packet.read()))
    return read_varint(packet), packet


def connect(host, port):
    assert ipaddress.ip_address(host).is_loopback, "The fixture only uses loopback"
    return socket.create_connection((host, port), timeout=12)


def handshake(sock, virtual_host, port, next_state):
    send_packet(sock, 0, varint(767) + mc_string(virtual_host) + struct.pack(">HB", port, next_state))


def check_status(args):
    with connect(args.host, args.port) as sock, sock.makefile("rb") as stream:
        handshake(sock, args.virtual_host, args.port, 1)
        send_packet(sock, 0)
        packet_id, packet = read_packet(stream)
        assert packet_id == 0
        assert json.loads(read_mc_string(packet))["version"]["protocol"] > 0


def finish_configuration(sock, stream, compression):
    # Respond using the Minecraft 1.21.1 configuration packet IDs.
    while True:
        packet_id, packet = read_packet(stream, compression)
        if packet_id == 1:
            channel = read_mc_string(packet)
            if channel == "c:version":
                send_packet(sock, 2, mc_string(channel) + packet.read(), compression)
            elif channel == "c:register":
                send_packet(sock, 2, mc_string(channel) + b"\1" + mc_string("play") + b"\0", compression)
        elif packet_id == 2:
            reason = packet.read().decode("utf-8", errors="replace")
            return "disconnect", reason
        elif packet_id == 3:
            send_packet(sock, 3, compression=compression)
            break
        elif packet_id in (4, 5):
            send_packet(sock, packet_id, packet.read(), compression)
        elif packet_id == 14:
            send_packet(sock, 7, b"\0", compression)

    while True:
        packet_id, _ = read_packet(stream, compression)
        if packet_id == 0x2B:
            return "play", ""


def login(args, username, port=None, update=None, login_reply="true"):
    port = args.port if port is None else port
    offered = False
    compression = None
    with connect(args.host, port) as sock, sock.makefile("rb") as stream:
        handshake(sock, args.virtual_host, port, 2)
        send_packet(sock, 0, mc_string(username) + uuid.uuid4().bytes)
        while True:
            packet_id, packet = read_packet(stream, compression)
            if packet_id == 0:
                return "disconnect", read_mc_string(packet), offered
            if packet_id == 2:
                send_packet(sock, 3, compression=compression)
                result, reason = finish_configuration(sock, stream, compression)
                return result, reason, offered
            if packet_id == 3:
                compression = read_varint(packet)
            elif packet_id == 4:
                query_id = read_varint(packet)
                channel = read_mc_string(packet)
                response = b"\0"
                if channel == "automodpack:handshake":
                    server = json.loads(read_mc_string(packet))
                    assert server["amVersion"]
                    if args.automodpack_version:
                        assert server["amVersion"] == args.automodpack_version
                    assert server["mcVersion"] == "1.21.1" and "neoforge" in server["loaders"]
                    data = {"loaders": ["neoforge"], "amVersion": server["amVersion"], "mcVersion": "1.21.1"}
                    response = b"\1" + mc_string(json.dumps(data))
                elif channel == "automodpack:data":
                    offered = True
                    data = json.loads(read_mc_string(packet))
                    assert data["connectionMode"] == "MAGIC"
                    if update:
                        update(data)
                    response = b"\1" + mc_string(login_reply)
                send_packet(sock, 2, varint(query_id) + response, compression)
            else:
                raise AssertionError(f"Unexpected login packet ID {packet_id}")


def magic(sock, hostname, fragmented=False):
    host_bytes = hostname.encode()
    request = b"AMMH" + struct.pack(">H", len(host_bytes)) + host_bytes
    if fragmented:
        sock.sendall(request[:2])
        sock.sendall(request[2:])
    else:
        sock.sendall(request)
    with sock.makefile("rb") as stream:
        return stream.read(4)


def http(args, context, pin, endpoint_host, endpoint_port, secret, path, interrupt=False):
    with connect(args.host, endpoint_port) as sock:
        assert magic(sock, endpoint_host, fragmented=True) == b"AMOK", "MAGIC did not return AMOK"
        with context.wrap_socket(sock, server_hostname=endpoint_host) as tls:
            assert hashlib.sha256(tls.getpeercert(binary_form=True)).digest() == pin
            host = f"[{endpoint_host}]" if ":" in endpoint_host else endpoint_host
            tls.sendall(
                f"GET {path} HTTP/1.1\r\nHost: {host}:{endpoint_port}\r\n"
                f"Authorization: Bearer {secret}\r\nConnection: close\r\n\r\n".encode()
            )
            with HTTPResponse(tls) as response:
                response.begin()
                return response.status, response.read(1024) if interrupt else response.read()


def verify_download(args, data):
    endpoint_host = data["endpointHost"] or args.virtual_host
    endpoint_port = args.port if data["endpointPort"] == -1 else data["endpointPort"]
    assert endpoint_port == args.port, "Login notified the client of a second port"
    assert endpoint_host == args.virtual_host, "Login notified the client of a different host"
    assert data["requireModpack"] is True
    secret = data["secret"]["secret"]
    assert len(secret) == 43

    # The fixture certificate is the trust anchor. The exact leaf pin is checked
    # before the login-issued credential is sent, mirroring AutoModpack's pin.
    certificate = args.certificate.read_text(encoding="ascii")
    pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificate)).digest()
    context = ssl.create_default_context(cafile=str(args.certificate))
    context.check_hostname = False

    def get(path, token=secret, interrupt=False):
        return http(args, context, pin, endpoint_host, endpoint_port, token, path, interrupt)

    status, body = get("/head")
    assert status == 200, f"Authenticated manifest returned HTTP {status}"
    manifest = json.loads(body)
    assert manifest, "Empty modpack manifest"
    if args.present or args.absent:
        groups = (
            group for category in manifest["policy"]["categories"].values()
            for group in category.values()
        )
        files = {path for group in groups for path in group["files"]}
        for path in args.present:
            assert path in files, f"Expected manifest entry {path}"
        for path in args.absent:
            assert path not in files, f"Obsolete manifest entry {path}"
    bad_status, _ = get("/head", "A" * 43)
    assert bad_status in (401, 403), f"Invalid secret returned HTTP {bad_status}"

    if args.object:
        path = f"/objects/{args.object}"
        status, partial = get(path, interrupt=True)
        assert status == 200 and partial
        status, content = get(path)
        assert status == 200
        assert hashlib.sha1(content).hexdigest() == args.object, "Downloaded object checksum differs"


def verify_untrusted_certificate(args):
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    with connect(args.host, args.port) as sock:
        assert magic(sock, args.virtual_host) == b"AMOK"
        try:
            with context.wrap_socket(sock, server_hostname=args.virtual_host):
                raise AssertionError("TLS accepted the fixture certificate without a trust anchor")
        except ssl.SSLCertVerificationError:
            print("TLS rejected an untrusted certificate")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", default=25565, type=int)
    parser.add_argument("--backend-port", type=int)
    parser.add_argument("--virtual-host", default="localhost")
    parser.add_argument("--certificate", type=Path)
    parser.add_argument("--automodpack-version", default="5.0.0-rc.7",
                        help="Expected AutoModpack server version; empty accepts the advertised upstream version")
    parser.add_argument("--object", help="Optional SHA-1 of an installed fixture object")
    parser.add_argument("--present", action="append", default=[], help="Expected path in the modpack manifest")
    parser.add_argument("--absent", action="append", default=[], help="Removed path in the modpack manifest")
    parser.add_argument("--repeat", type=int, default=0, help="Additional sequential login and download cycles")
    parser.add_argument("--expect", choices=("fixed", "baseline"), default="fixed")
    args = parser.parse_args()

    check_status(args)
    print("Minecraft status passed")
    if args.expect == "baseline":
        result, _, offered = login(args, "AmvBaseline")
        assert result == "disconnect" and offered
        with connect(args.host, args.port) as sock:
            assert magic(sock, args.virtual_host) == b"", "Baseline unexpectedly reached AMOK"
        print("Baseline reproduced EOF after Minecraft login delivered its AutoModpack offer")
        return
    if not args.certificate:
        parser.error("--certificate is required for verifying the fixed TLS transport")
    verify_untrusted_certificate(args)

    def check_player(username):
        def update(data):
            verify_download(args, data)

        result, reason, offered = login(args, username, update=update)
        assert result == "disconnect" and offered, f"Unexpected initial login result: {result} {reason}"
        assert "Install/Update modpack to join" in reason, reason

    check_player("AmvFirst")
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(check_player, ("AmvFirst", "AmvSecond", "AmvThird", "AmvFourth")))
    print("First and repeated login offers, concurrent MAGIC/TLS, and authentication passed")
    for _ in range(args.repeat):
        check_player("AmvRepeat")
    if args.repeat:
        print(f"{args.repeat} additional login and download cycles passed")
    result, _, offered = login(args, "AmvFirst", login_reply="false")
    assert result == "play" and offered, "Post-sync login did not reach the Minecraft play phase"
    print("Post-sync login reached the Minecraft play phase")
    if args.present or args.absent:
        print("Modpack manifest entries matched the expected published generation")
    if args.backend_port:
        result, reason, _ = login(args, "AmvDirect", port=args.backend_port)
        assert result == "disconnect" and ("velocity" in reason.lower() or "forward" in reason.lower())
        print("Direct backend login denied by modern forwarding")


if __name__ == "__main__":
    main()
