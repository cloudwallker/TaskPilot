package dev.taskpilot;

import java.math.BigDecimal;
import java.math.MathContext;
import java.text.Normalizer;

/** Decimal expression parser. No scripts, identifiers, network or implicit multiplication. */
final class DecimalFormula {
    private static final MathContext MC = MathContext.DECIMAL128;
    private final String input;
    private int pos;

    private DecimalFormula(String input) {
        this.input = Normalizer.normalize(input, Normalizer.Form.NFKC).replace('×','*').replace('÷','/');
    }

    static String calculate(String expression) {
        if (expression == null || expression.isBlank() || expression.length() > 200)
            throw new IllegalArgumentException("表达式须为 1 至 200 个字符");
        var parser = new DecimalFormula(expression);
        BigDecimal value = parser.sum(0);
        parser.space();
        if (parser.pos != parser.input.length()) throw new IllegalArgumentException("仅接受数字、括号和四则运算");
        String result = value.stripTrailingZeros().toPlainString();
        if (result.length() > 256) throw new IllegalArgumentException("结果超出长度限制");
        return result;
    }

    private void space() {
        while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
    }

    private boolean take(char symbol) {
        space();
        if (pos == input.length() || input.charAt(pos) != symbol) return false;
        pos++;
        return true;
    }

    private BigDecimal sum(int depth) {
        BigDecimal value = product(depth);
        for (;;) {
            if (take('+')) value = value.add(product(depth),MC);
            else if (take('-')) value = value.subtract(product(depth),MC);
            else return value;
        }
    }

    private BigDecimal product(int depth) {
        BigDecimal value = factor(depth);
        for (;;) {
            if (take('*')) value = value.multiply(factor(depth),MC);
            else if (take('/')) {
                var divisor = factor(depth);
                if (divisor.signum() == 0) throw new IllegalArgumentException("除数不能为零");
                value = value.divide(divisor,MC);
            } else return value;
        }
    }

    private BigDecimal factor(int depth) {
        if (depth > 20) throw new IllegalArgumentException("括号嵌套过深");
        boolean negative = take('-');
        if (!negative) take('+');
        BigDecimal value;
        if (take('(')) {
            value = sum(depth + 1);
            if (!take(')')) throw new IllegalArgumentException("缺少右括号");
        } else {
            space();
            int start = pos;
            while (pos < input.length() && (Character.isDigit(input.charAt(pos)) || input.charAt(pos) == '.')) pos++;
            String number = input.substring(start,pos);
            if (number.length() > 34 || !number.matches("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"))
                throw new IllegalArgumentException("请输入最多 34 位的十进制数");
            value = new BigDecimal(number,MC);
        }
        if (take('%')) value = value.movePointLeft(2);
        return negative ? value.negate() : value;
    }
}
