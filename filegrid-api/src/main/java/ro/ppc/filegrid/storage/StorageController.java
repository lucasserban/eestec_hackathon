package ro.ppc.filegrid.storage;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/storage")
public class StorageController {

    private final StorageHealthMonitor monitor;

    public StorageController(StorageHealthMonitor monitor) {
        this.monitor = monitor;
    }

    @GetMapping("/health")
    public List<StorageHealthMonitor.Snapshot> health() {
        return monitor.all();
    }
}
