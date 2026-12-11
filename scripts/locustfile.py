from collections import Counter
from locust import HttpUser, task, between, events

# Track which backend server handled each request
server_hits = Counter()
retried_count = 0


class CollegeSiteUser(HttpUser):
    # Simulates real user think-time (0.2s to 1.0s between page clicks)
    wait_time = between(0.2, 1.0)

    # SmartLB-AI matches incoming requests by the Host header
    default_headers = {
        "Host": "sample-clg.local",
    }

    @task(5)
    def view_home(self):
        self._visit("/")

    @task(2)
    def view_about(self):
        self._visit("/about")

    @task(3)
    def view_departments(self):
        self._visit("/departments")

    @task(2)
    def view_admissions(self):
        self._visit("/admissions")

    @task(1)
    def view_contact(self):
        self._visit("/contact")

    def _visit(self, path: str):
        global retried_count
        with self.client.get(
            path,
            headers=self.default_headers,
            catch_response=True,
        ) as response:
            target = response.headers.get("X-SmartLB-Target-Server", "UNKNOWN")
            retried = response.headers.get("X-SmartLB-Retried", "false").lower() == "true"

            server_hits[target] += 1
            if retried:
                retried_count += 1

            # Treat 200 (and 404 if a sample route isn't defined) cleanly, fail on 5xx
            if response.status_code >= 500:
                response.failure(f"Backend error {response.status_code} from {target}")
            else:
                response.success()


@events.test_stop.add_listener
def on_test_stop(environment, **kwargs):
    total = sum(server_hits.values())
    print("\n" + "=" * 55)
    print("SmartLB-AI Load Test Routing Distribution")
    print("=" * 55)
    for server, count in sorted(server_hits.items()):
        pct = (count / total * 100) if total else 0.0
        print(f"  {server:<12} {count:>6} requests ({pct:5.1f}%)")
    print("-" * 55)
    print(f"  Total Requests : {total}")
    print(f"  Retried (502/3): {retried_count}")
    print("=" * 55 + "\n")
