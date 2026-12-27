import socket

import psutil
import requests


def get_cpu_usage():
    return psutil.cpu_percent()


def get_ram_usage_percentage():
    return psutil.virtual_memory().percent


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
