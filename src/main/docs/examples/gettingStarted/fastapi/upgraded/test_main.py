import requests

from micronaut.test.extensions.junit5.annotation import MicronautTest
from pyronaut import context
from pyronaut.build import Dependency


Dependency(
    group="io.micronaut.pyronaut",
    module="micronaut-pyronaut-requests",
    scope=Dependency.Scope.TEST,
)


MicronautTest()


def test_root(application_context: context.ApplicationContext):
    client = requests.with_context(application_context)
    response = client.get("/")
    assert response.json() == {"Hello": "World"}


def test_read_item(application_context: context.ApplicationContext):
    client = requests.with_context(application_context)
    response = client.get("/items/5", params={"q": "somequery"})
    assert response.json() == {
        "item_id": 5,
        "q": "somequery",
    }


def test_update_item(application_context: context.ApplicationContext):
    client = requests.with_context(application_context)
    response = client.put(
        "/items/5",
        json={"name": "Foo", "price": 42.0, "is_offer": True},
    )
    assert response.json() == {
        "item_name": "Foo",
        "item_id": 5,
    }


def test_item_validation(application_context: context.ApplicationContext):
    client = requests.with_context(application_context)
    response = client.put(
        "/items/5",
        json={"name": "", "price": -1},
    )
    assert response.status_code == 422
    assert sorted(violation["field"] for violation in response.json()["violations"]) == ["item.name", "item.price"]


def test_item_id_conversion(application_context: context.ApplicationContext):
    client = requests.with_context(application_context)
    response = client.get("/items/foo")
    assert response.status_code == 422
    assert response.headers["Content-Type"].startswith("application/problem+json")
    assert [violation["field"] for violation in response.json()["violations"]] == ["item_id"]
