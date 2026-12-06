package com.example.demoFde_01.aiTools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class CalculatorTool {

    @Tool(description = """
            Performs Arithmetic Calculations.
            Operations like:add,subtract,multiply,divide,mod,power.
            """)
    public double calculate(
            @ToolParam(description = "op : add,subtract,multiply,divide,mod,power.")
            String op ,
            @ToolParam(description = "FirstNumber")
            double a,
            @ToolParam(description = "SecondNumber")
            double b) {
        switch (op) {
            case "add" -> {
                return a + b;
            }
            case "subtract" -> {
                return a - b;
            }
            case "multiply" -> {
                return a * b;
            }
            case "divide" -> {
                if (b == 0) {
                    throw new IllegalArgumentException("Can't Divide by zero");
                }
                return a / b;
            }
            case "mod" -> {
                if (b == 0) {
                    throw new IllegalArgumentException("Can't Divide by zero");
                }
                return a % b;
            }
            case "power" -> {
                return Math.pow(a, b);
            }
            default -> throw new IllegalArgumentException("Unknown operation" + op);
        }
    }
}
