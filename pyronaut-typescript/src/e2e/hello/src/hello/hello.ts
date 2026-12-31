import { Controller, Get } from "java:io.micronaut.http.annotation";
import { Singleton } from "java:jakarta.inject";

@Singleton
export class Greeter {
    greet(name: string): string {
        return `Hello, ${name}`;
    }
}

@Controller("/hello")
export class HelloController {
    constructor(private readonly greeter: Greeter) {
    }

    @Get("/{name}")
    hello(name: string): string {
        return this.greeter.greet(name);
    }
}
