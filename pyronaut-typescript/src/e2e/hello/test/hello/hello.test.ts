import { describe, expect, it } from "vitest";
import { inject } from "micronaut/test";
import { Greeter } from "./hello";

// The tests run inside the application: a test asks it for a bean
describe("the greeter", () => {
    it("greets by name", () => {
        expect(inject(Greeter).greet("Ada")).toBe("Hello, Ada");
    });
});
