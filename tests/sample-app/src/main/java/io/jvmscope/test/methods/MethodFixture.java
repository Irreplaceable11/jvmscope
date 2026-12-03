package io.jvmscope.test.methods;

import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;

@RestController
public class MethodFixture {
    private final Pricing pricing;
    MethodFixture(Pricing pricing) { this.pricing = pricing; }

    @GetMapping("/methods/{step}/{count}")
    public int run(@PathVariable String step, @PathVariable int count) {
        if ("accessors".equals(step)) return getRolePage(count);
        return pricing.price(count);
    }

    private int getRolePage(int count) {
        RoleRow row = new RoleRow();
        for (int i = 0; i < count; i++) {
            row.setCount(row.getCount() + 1);
            row.setCanDelete(true).isCanDelete();
        }
        row.setCheckedCount(count);
        return row.isSuperAdmin() ? row.getVisibleRolePage() : 0;
    }
}

class RoleRow {
    private int count;
    private boolean canDelete;
    int getCount() { return count; }
    void setCount(int count) { this.count = count; }
    boolean isCanDelete() { return canDelete; }
    RoleRow setCanDelete(boolean value) { canDelete = value; return this; }
    void setCheckedCount(int value) {
        if (value < 0) throw new IllegalArgumentException();
        count = value;
    }
    boolean isSuperAdmin() { return canDelete && count > 0; }
    int getVisibleRolePage() { return Math.min(getCount(), 42); }
}

interface Pricing { int price(int count); }

@Service
class PricingService implements Pricing {
    public int price(int count) {
        for (int i = 0; i < count; i++) check();
        try { fail(); } catch (IllegalStateException expected) { /* business handles the exception */ }
        return CompletableFuture.supplyAsync(this::worker).join();
    }

    private void check() {}
    private void fail() { throw new IllegalStateException("fixture"); }
    private int worker() { return 42; }
}
