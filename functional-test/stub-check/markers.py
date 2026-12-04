# Copyright 2017-2026 original authors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Type checked by Pyright in strict mode against the IDE stubs pyronaut install writes for the fixture app.

Every ``# type: ignore`` must silence a real error: the check fails on an unnecessary one, which is how a call with
wrong arguments proves that a decorated function kept its parameter types.
"""
from typing_extensions import assert_type

from jakarta.inject import Inject
from micronaut.http.annotation import Controller, Get, Header, QueryValue
from micronaut.context import ApplicationContext
from pyronaut import http, validation

context: ApplicationContext = Inject()


@Get("/search")
def search(q: str = validation.NotBlank() & validation.Size(max=50),
           trace: str = Header("X-Trace"),
           limit: int = QueryValue("n")) -> str:
    return f"{q}:{trace}:{limit}"


@http.Controller("/books")
class BookController:
    @http.Get("/{title}")
    def find(self, title: str, trace: str = http.Header("X-Trace") & validation.NotBlank()) -> str:
        return f"{title}:{trace}"


@Controller("/plain")
class PlainController:
    pass


assert_type(search("q", "t", 1), str)
assert_type(BookController().find("t", "x"), str)
assert_type(PlainController(), PlainController)
assert_type(context, ApplicationContext)
search(42, "t", 1)  # type: ignore
search("q", "t", "1")  # type: ignore
BookController().find(42, "x")  # type: ignore
