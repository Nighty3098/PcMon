from fastapi import FastAPI

from utils import (
    get_cpu_usage,
    get_disk_percentage,
    get_free_gb,
    get_global_ip,
    get_local_ip,
    get_ram_total_gb,
    get_ram_usage_gb,
    get_ram_usage_percentage,
)

app = FastAPI()


@app.get("/")
def read_root():
    return {"msg": "MEOW :)"}


@app.get("/stats")
def read_item():
    return {
        "cpu": get_cpu_usage(),
        "ram_percentage": get_ram_usage_percentage(),
        "ram_usage_gb": get_ram_usage_gb(),
        "ram_total_gb": get_ram_total_gb(),
        "global_ip": get_global_ip(),
        "local_ip": get_local_ip(),
        "disk_percentage": get_disk_percentage(),
        "disk_free_gb": get_free_gb(),
    }
