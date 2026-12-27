import socket
import time

import docker
import psutil
import requests


def get_cpu_usage():
    return psutil.cpu_percent()


def get_ram_usage_gb():
    return round(psutil.virtual_memory().used / (1024**3))


def get_ram_total_gb():
    return round(psutil.virtual_memory().total / (1024**3))


def get_global_ip():
    try:
        response = requests.get("https://api.ipify.org/?format=text")
        return response.text
    except requests.RequestException:
        response = requests.get("https://ifconfig.me/ip")
        return response.text


def get_disk_percentage():
    return psutil.disk_usage("/").percent


def get_free_gb():
    return round(psutil.disk_usage("/").free / (1024**3))


def get_local_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        local_ip = s.getsockname()[0]
    except Exception:
        local_ip = "127.0.0.1"
    finally:
        s.close()
    return local_ip


def read_proc_net(interface="lo"):
    with open("/proc/net/dev", "r") as f:
        for line in f:
            if ":" in line:
                iface, data = line.split(":", 1)
                if iface.strip() == interface:
                    fields = data.split()
                    rx_bytes = int(fields[0])  # Download
                    tx_bytes = int(fields[8])  # Upload
                    return rx_bytes, tx_bytes
    raise ValueError(f"Интерфейс {interface} не найден")


def get_network_usage(interface="lo"):
    rx1, tx1 = read_proc_net(interface)
    time.sleep(1)
    rx2, tx2 = read_proc_net(interface)

    down_mbps = ((rx2 - rx1) * 8) / 1_000_000
    up_mbps = ((tx2 - tx1) * 8) / 1_000_000

    return f"Download: {down_mbps:.2f} Mb/s Upload: {up_mbps:.2f} Mb/s"


def get_swap_usage_gb():
    return round(psutil.swap_memory().used / (1024**3), 2)


def get_swap_total_gb():
    return round(psutil.swap_memory().total / (1024**3), 2)


def load_avg():
    return psutil.getloadavg()


def get_docker_stats() -> list[dict]:
    """Возвращает запущенные контейнеры в виде [{server, port, status}, ...]."""
    client = docker.from_env()
    result = []

    for container in client.containers.list(all=False):
        name = container.name
        status = container.status

        ports = container.attrs["NetworkSettings"]["Ports"] or {}
        port_strs = []
        for container_port, bindings in ports.items():
            cport = container_port.split("/")[0]
            if bindings:
                for b in bindings:
                    port_strs.append(f"{b['HostPort']}:{cport}")
            else:
                port_strs.append(cport)

        result.append(
            {
                "server": name,
                "port": ", ".join(port_strs) if port_strs else "—",
                "status": status,
            }
        )

    return result
