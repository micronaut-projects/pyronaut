from pyronaut import http


@http.get("/")
def read_root() -> dict:
    return {"Hello": "World"}
