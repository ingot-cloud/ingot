"""Offline Swarm contract. Only 'docker stack config' may use the real CLI."""
from contextlib import redirect_stdout, redirect_stderr
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent))
import swarm_deploy as swarm
from swarm_capacity import Demand


class SwarmTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="swarm fixture ")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.template = self.root / "custom stack.yml"
        shutil.copy(swarm.DEFAULT_COMPOSE, self.template)
        runtime = self.root / "services-env"
        runtime.mkdir()
        for name in ("common", "gateway", "auth", "bff", "member", "iam", "security", "file"):
            (runtime / (name + ".env")).write_text("TEST_VALUE='sensitive fixture'\n")
        (self.root / ".env").write_text("IAM_DATABASE=fixture\n")
        self.net = dict(Id="net1", Name=swarm.NETWORK, Scope="swarm", Driver="overlay",
                        Options={"encrypted": ""}, IPAM={"Config": [{"Subnet": "10.30.0.0/24"}]})
        self.listing = "net1 ingot-overlay"
        self.state = dict(LocalNodeState="active", ControlAvailable=True)
        self.nodes = "w1 worker active ready linux 16000000000 33000000000"
        self.mesh = dict(Id="mesh", Name="custom", Ingress=True, Driver="overlay", Scope="swarm",
                         Options={"encrypted": ""}, Containers={"custom-sbox": {"EndpointID": "local"}},
                         Peers=[{"IP": "10.0.0.1"}, {"IP": "10.0.0.2"}])
        self.tasks = {}
        self.actual_ports = []
        self.state_after = "completed"
        self.replicas = {}
        self.task_states = None
        self.node_states = "w1 Ready"
        self.model = dict(services={"ingot-auth": dict(image="fixture:1", networks={"extnet": None},
                                                        healthcheck={"test": ["CMD", "true"]},
                                                        deploy={"resources": {"reservations": {"cpus": "1", "memory": "1g"}}})},
                          networks={"extnet": dict(name=swarm.NETWORK, external=True)})
        self.targets = {"ingot_ingot-auth": "net1", "ingot_ingot-iam": "net1"}
        self.events = []
        self.failure = None
        self.real_render = False
        self.real_query = swarm.query
        cli = patch.object(swarm, "query", side_effect=self.docker)
        self.cli = cli.start()
        self.addCleanup(cli.stop)
        clean = patch.dict(os.environ, {k: os.environ[k] for k in ("PATH", "HOME")}, clear=True)
        clean.start()
        self.addCleanup(clean.stop)

    def docker(self, *args, **kwargs):
        op = " ".join(args[:2])
        self.events.append(op)
        if op == self.failure:
            raise swarm.Problem("Docker rejected operation")
        if op == "info --format":
            return json.dumps(self.state)
        if op == "node ls":
            if ".ID" in args[-1]:
                return self.node_states
            if "--format" in args:
                return "Ready\nReady"
            return "\n".join(line.split()[0] for line in self.nodes.splitlines())
        if op == "node inspect":
            return self.nodes
        if op == "node ps":
            return " ".join(list(self.tasks) * 2)
        if op == "service ps":
            self.current = self.task_states if self.task_states is not None else {
                f"{sid}-{slot}": f"{sid} {slot} running running w1"
                for sid in args[4:] for slot in range(1, self.replicas.get(sid.removeprefix("id-"), 1) + 1)}
            return "\n".join(self.current)
        if op == "inspect --type":
            if ".DesiredState" in args[4]:
                return "\n".join(self.current[k] for k in args[5:])
            return "\n".join(self.tasks[k] for k in args[5:])
        if op == "service ls":
            if "label=io.ingot.direct.owner" in args:
                return getattr(self, "managed", "")
            return "\n".join(self.targets)
        if op == "network ls":
            if "--filter" in args:
                return "net1\nmesh"
            return self.listing
        if op == "network inspect":
            if args[-1] == "mesh":
                return json.dumps(self.mesh) if self.mesh else ""
            self.assertEqual(args[-1], "net1")
            return json.dumps(self.net)
        if op == "network create":
            self.assertEqual(args[args.index("--driver") + 1], "overlay")
            self.assertEqual(args[args.index("--opt") + 1], "encrypted")
            self.assertEqual(args[-1], swarm.NETWORK)
            self.listing = "net1 ingot-overlay"
            return "net1"
        if op in ("stack config", "stack deploy"):
            self.assertEqual(args[2:4], ("-c", "-"))
            self.assertEqual(kwargs["cwd"], self.root.resolve())
            scratch = Path(kwargs["env"]["INGOT_SERVICE_ENV_DIR"])
            self.assertEqual((scratch / "iam.env").stat().st_mode & 0o777, 0o600)
            if op == "stack config":
                self.snapshot = (kwargs["source"], scratch)
                if self.real_render:
                    return self.real_query(*args, **kwargs)
                return json.dumps(self.model)
            self.assertEqual(self.snapshot, (kwargs["source"], scratch))
            self.assertEqual(args[-1], "ingot")
            return ""
        if op == "stack services":
            return "\n".join(self.targets)
        if op == "service inspect":
            if ".UpdateStatus" in args[3]:
                return "\n".join(f"id-{n} {n} ingot {self.replicas.get(n, 1)} {self.state_after}" for n in args[4:])
            if ".ID" in args[3]:
                return "\n".join(f"id-{n} {n}" for n in args[4:])
            return json.dumps(dict(
                TaskTemplate=dict(Networks=[{"Target": self.targets[args[-1]]}],
                                  Resources=dict(Reservations=dict(NanoCPUs=10**9, MemoryBytes=2**30)),
                                  ContainerSpec=dict(Healthcheck=dict(Test=["CMD", "true"]))),
                EndpointSpec=dict(Ports=self.actual_ports if args[-1].endswith("gateway") else []),
                Mode=dict(Replicated=dict(Replicas=1))))
        if op == "service scale":
            target, count = args[-1].split("=")
            self.replicas[target] = int(count)
            return ""
        if op == "service update":
            return ""
        if op in ("swarm init", "swarm join"):
            self.state.update(LocalNodeState="active", ControlAvailable=op == "swarm init")
            return "SWMTKN-hidden-fixture"
        self.fail(f"Unexpected Docker operation {op}")

    def invoke(self, *args, stdin="", reject=False):
        self.events.clear()
        output = io.StringIO()
        with patch.object(sys, "argv", ["swarm-deploy.sh", *map(str, args)]), \
                patch.object(sys, "stdin", io.StringIO(stdin)), redirect_stdout(output), redirect_stderr(output):
            if reject:
                with self.assertRaises((swarm.Problem, SystemExit)):
                    swarm.main()
                self.assertFalse({"stack deploy", "service scale", "service update"} & set(self.events))
            else:
                swarm.main()
        self.assertNotIn("SWMTKN-", output.getvalue())
        self.assertNotIn("sensitive fixture", output.getvalue())

    def test_encrypted_creation_after_exact_lookup_and_idempotent_reuse(self):
        self.listing = "net2 ingot-overlay-dev"
        self.invoke("deploy", self.template)
        submit = self.events.index("stack deploy")
        self.assertEqual(self.events[submit - 3:submit + 1], ["network create", "network ls", "network inspect", "stack deploy"])
        self.assertFalse(self.snapshot[1].exists())
        self.invoke("network", "--subnet", "10.30.0.0/24")
        self.assertNotIn("network create", self.events)
        self.invoke("network", "--subnet", "10.31.0.0/24", reject=True)

    def test_external_deploy_cannot_replace_managed_secrets(self):
        self.managed = "ingot_ingot-iam"
        self.invoke("deploy", self.template, reject=True)
        self.assertNotIn("network create", self.events)

    def test_check_is_read_only_even_when_missing(self):
        self.invoke("check", self.template)
        self.assertEqual(self.events[-1], "network inspect")
        self.listing = ""
        self.invoke("check", self.template, reject=True)
        self.assertNotIn("network create", self.events)

    def test_wrong_network_or_ambiguous_name_is_not_replaced(self):
        for field, value in [("Driver", "bridge"), ("Scope", "local"), ("Id", "different"),
                             ("Name", "other"), ("Ingress", True), ("ConfigOnly", True),
                             ("Options", None), ("Options", {}), ("Options", {"encrypted": "false"})]:
            with self.subTest(field=field, value=value), patch.dict(self.net, {field: value}):
                self.invoke("deploy", self.template, reject=True)
                self.assertNotIn("network create", self.events)
        self.listing += "\nnet2 ingot-overlay"
        self.invoke("network", reject=True)
        self.assertNotIn("network create", self.events)

    def test_docker_failures_and_unencrypted_readback_stop_before_deploy(self):
        for op in ("network ls", "network inspect", "network create", "stack config"):
            self.failure = op
            self.listing = "" if op == "network create" else "net1 ingot-overlay"
            self.invoke("deploy", self.template, reject=True)
            self.assertEqual(self.events[-1], op)
            render = next(call for call in reversed(self.cli.call_args_list) if call.args[:2] == ("stack", "config"))
            self.assertFalse(Path(render.kwargs["env"]["INGOT_SERVICE_ENV_DIR"]).exists())
        self.failure = None
        self.listing = ""
        self.net["Options"] = {}
        self.invoke("deploy", self.template, reject=True)
        self.assertIn("network create", self.events)

    def test_wrong_context_and_worker_requirements(self):
        self.state["ControlAvailable"] = False
        self.invoke("network", reject=True)
        self.state["ControlAvailable"] = True
        self.invoke("leave", stdin="y\n", reject=True)
        for row in ("manager active ready linux", "worker drain ready linux",
                    "worker active down linux", "worker active ready windows"):
            self.nodes = f"w1 {row} 1000000000 4000000000"
            self.invoke("deploy", self.template, reject=True)
            self.assertNotIn("network ls", self.events)

    def test_custom_compose_must_use_verified_network(self):
        for field, value in [("networks", {}), ("networks", {"extnet": None, "extra": None}),
                             ("ports", [5100]), ("image", "registry/ingot/auth:")]:
            with patch.dict(self.model["services"]["ingot-auth"], {field: value}):
                self.invoke("deploy", self.template, reject=True)
                self.assertNotIn("network create", self.events)
        self.model["networks"]["extnet"]["name"] = "another"
        self.invoke("deploy", self.template, reject=True)

    def test_compose_environment_cannot_switch_docker_context(self):
        self.template.write_text(self.template.read_text() + "\n# ${DOCKER_HOST}\n")
        (self.root / ".env").write_text("IAM_DATABASE=fixture\nDOCKER_HOST=invalid\n")
        self.invoke("deploy", self.template, reject=True)
        self.assertFalse(self.events)

    def test_failed_stack_submission_propagates_and_cleans_up(self):
        self.failure = "stack deploy"
        with self.assertRaisesRegex(swarm.Problem, "Docker rejected"):
            with redirect_stdout(io.StringIO()):
                swarm.deploy(self.template, submit=True)
        self.assertEqual(self.events[-1], "stack deploy")
        self.assertFalse(self.snapshot[1].exists())

    def test_maintenance_prechecks_all_targets_and_does_not_create_network(self):
        self.invoke("update")
        self.assertEqual(self.events.count("service update"), 2)
        self.assertEqual(self.events[-10:], ["service update", "service inspect", "service ps",
                                             "node ls", "inspect --type"] * 2)
        self.invoke("scale", "ingot-iam", 2)
        self.cli.assert_any_call("service", "scale", "--detach=true", "ingot_ingot-iam=2")
        self.targets["ingot_ingot-iam"] = "other"
        self.invoke("update", reject=True)
        self.invoke("scale", "ingot_ingot-iam", 2, reject=True)
        self.invoke("scale", "missing", 1, reject=True)
        self.invoke("scale", "ingot-auth", -1, reject=True)
        self.listing = ""
        self.invoke("update", reject=True)
        self.assertNotIn("network create", self.events)
        self.net["Options"] = {}
        self.listing = "net1 ingot-overlay"
        self.invoke("scale", "ingot-auth", 1, reject=True)

    def test_capacity_checks_each_worker_and_blocks_before_any_write(self):
        self.nodes = "w1 worker active ready linux 1000000000 8000000000\nw2 worker active ready linux 3000000000 900000000"
        # Plenty of total CPU and memory, but no worker can take a 2 CPU / 1 GiB task.
        self.model["services"]["ingot-auth"]["deploy"]["resources"]["reservations"]["cpus"] = "2"
        for command in ("check", "deploy"):
            self.invoke(command, self.template, reject=True)
            self.assertNotIn("network create", self.events)
        self.invoke("update", reject=True)
        self.invoke("scale", "ingot-auth", 3, reject=True)

    def test_duplicate_ids_existing_replicas_and_external_reservations(self):
        self.nodes = "w1 worker active ready linux 3000000000 4000000000"
        resources = json.dumps({"Reservations": {"NanoCPUs": 10**9, "MemoryBytes": 2**30}})
        self.tasks = {"a": "w1 id-ingot_ingot-auth running " + resources,
                      "b": "w1 other running " + resources, "c": "w1 other shutdown " + resources}
        self.invoke("update")
        self.invoke("scale", "ingot-auth", 2, reject=True)
        self.tasks.pop("b")
        self.invoke("scale", "ingot-auth", 2)

    def test_ingress_is_selected_by_flag_and_must_be_encrypted_and_ready(self):
        self.model["services"]["ingot-gateway"] = dict(self.model["services"]["ingot-auth"],
                                                      ports=[dict(mode="ingress", target=7980)])
        self.targets["ingot_ingot-gateway"] = "net1"
        self.actual_ports = [dict(PublishMode="ingress", TargetPort=7980)]
        self.invoke("deploy", self.template)
        for delta in (dict(Options={}), dict(Ingress=False), dict(ConfigOnly=True), dict(Id="wrong"),
                      dict(Peers=[{"IP": "10.0.0.1"}]), dict(Containers={})):
            with self.subTest(delta=delta), patch.dict(self.mesh, delta):
                self.invoke("deploy", self.template, reject=True)
                self.invoke("update", reject=True)
                self.invoke("scale", "ingot-auth", 2, reject=True)
        self.actual_ports[0]["PublishMode"] = "host"
        self.invoke("update", reject=True)
        self.model["services"]["ingot-gateway"]["ports"][0]["target"] = 8798
        self.invoke("check", self.template, reject=True)
        self.mesh = None
        self.invoke("check", self.template, reject=True)

    def test_rollout_policy_and_health_are_mandatory(self):
        service = self.model["services"]["ingot-auth"]
        for key in ("update_config", "rollback_config"):
            for policy in ({"order": "start-first"}, {"parallelism": 0}, {"parallelism": 2}):
                with patch.dict(service["deploy"], {key: policy}):
                    self.invoke("deploy", self.template, reject=True)
        for health in (None, {"test": ["NONE"]}, {"test": ["CMD", "true"], "disable": True}):
            with patch.dict(service, {"healthcheck": health}):
                self.invoke("deploy", self.template, reject=True)

    def test_paused_or_rolled_back_stack_is_not_restarted(self):
        for self.state_after in ("paused", "rollback_started", "rollback_completed", "rollback_paused"):
            with self.assertRaisesRegex(swarm.Problem, "回滚"):
                self.invoke("update")
            self.assertEqual(self.events.count("service update"), 0)

    def test_rollback_after_first_service_stops_remaining_restarts(self):
        def rollback(*args, **kwargs):
            if args[:2] == ("service", "update"):
                self.state_after = "rollback_completed"
            return self.docker(*args, **kwargs)
        self.cli.side_effect = rollback
        with self.assertRaisesRegex(swarm.Problem, "回滚"):
            self.invoke("update")
        self.assertEqual(self.events.count("service update"), 1)

    def test_multireplica_spool_respects_bff_override(self):
        demand = Demand(2, 10**9, 2**30)
        env = {"SECURITY_EVENT_SPOOL_DIRECTORY": "/data/{{.Task.Slot}}",
               "BFF_SECURITY_SPOOL_DIRECTORY": "/data/bff"}
        swarm.verify_spool("ingot-auth", demand, env)
        with self.assertRaisesRegex(swarm.Problem, "Task.Slot"):
            swarm.verify_spool("ingot-bff", demand, env)
        env["BFF_SECURITY_SPOOL_DIRECTORY"] += "/{{ .Task.Slot }}"
        swarm.verify_spool("ingot-bff", demand, env)

    def test_wait_for_both_status_and_count_with_a_deadline(self):
        demand = {"ingot_ingot-auth": Demand(1, 10**9, 2**30)}
        with redirect_stdout(io.StringIO()), patch.object(swarm.time, "sleep") as sleep:
            self.state_after = "updating"

            def advance(_):
                self.state_after = "completed"
                self.task_states = {} if sleep.call_count == 1 else None

            sleep.side_effect = advance
            swarm.wait_ready(demand, restart=True)
            self.assertEqual(sleep.call_count, 2)
            self.state_after = "idle"
            with patch.object(swarm.time, "monotonic", side_effect=[0, 3]):
                with self.assertRaisesRegex(swarm.Problem, "等待超时"):
                    swarm.wait_ready(demand, restart=True, timeout=2)

    def test_worker_loss_and_replacement_require_live_distinct_slots(self):
        name = "ingot_ingot-auth"
        demand = {name: Demand(2, 10**9, 2**30)}
        self.replicas[name] = 2
        self.node_states = "w1 Ready\nw2 Down\nw3 Ready"
        prefix = "id-" + name + " "
        self.task_states = {"stable": prefix + "1 running running w1"}
        for state in ("2 running running w2", "2 running starting w3", "2 running pending -",
                      "1 running running w3", "2 shutdown running w2"):
            with self.subTest(state=state):
                self.task_states["lost"] = prefix + state
                self.assertEqual(swarm.pending_services(demand, False), [name])
        self.task_states["lost"] = prefix + "2 shutdown running w2"
        self.task_states["new"] = prefix + "2 running running w3"
        self.assertEqual(swarm.pending_services(demand, False), [])
        self.replicas[name] = 1
        self.assertEqual(swarm.pending_services(demand, False), [name])

    def test_large_service_and_incomplete_task_inspection(self):
        name = "ingot_ingot-auth"
        demand = {name: Demand(101, 10**9, 2**30)}
        self.replicas[name] = 101
        self.assertEqual(swarm.pending_services(demand, False), [])
        self.assertEqual(self.events.count("inspect --type"), 2)

        def changed(*args, **kwargs):
            if args[:2] == ("inspect", "--type"):
                return ""
            return self.docker(*args, **kwargs)

        self.cli.side_effect = changed
        with self.assertRaisesRegex(swarm.Problem, "任务清单"):
            swarm.pending_services(demand, False)

    def test_scale_to_zero_waits_for_online_tasks_only(self):
        name = "ingot_ingot-auth"
        demand = {name: Demand(0, 10**9, 2**30)}
        self.replicas[name] = 0
        self.task_states = {"old": f"id-{name} 1 shutdown running w1"}
        self.assertEqual(swarm.pending_services(demand, False), [name])
        self.node_states = "w1 Down\nw2 Ready"
        self.assertEqual(swarm.pending_services(demand, False), [])
        self.task_states = {}
        self.assertEqual(swarm.pending_services(demand, False), [])

    @unittest.skipUnless(shutil.which("docker"), "Requires Docker CLI for offline stack config")
    def test_templates_reservations_replicas_and_internal_proxy(self):
        self.real_render = True
        self.mesh = None
        for size, replicas, cpu, memory in (("4c8g", 1, 3.5, 7), ("8c16g", 1, 5.5, 10), ("16c32g", 2, 11, 20)):
            config = (swarm.HERE / f"env-templates/env.{size}.template").read_text()
            config = re.sub(r"(?m)^([A-Z]+_VERSION)=$", r"\1=test", config)
            (self.root / ".env").write_text(config.replace("IAM_DATABASE=\n", "IAM_DATABASE=fixture\n"))
            self.invoke("check", self.template, reject=True)
            with patch.object(swarm, "check_capacity") as check:
                self.invoke("check", "--internal-gateway", self.template)
                demands = check.call_args.args[-1]
                self.assertEqual(len(demands), 7)
                self.assertTrue(all(d.replicas == replicas for d in demands.values()))
                self.assertEqual(sum(d.cpu * replicas for d in demands.values()), cpu * 10**9)
                self.assertEqual(sum(d.memory * replicas for d in demands.values()), memory * 2**30)
                self.assertNotIn("ports:", self.snapshot[0])
                for key in ("VIRTUAL_HOST", "VIRTUAL_PORT", "LETSENCRYPT_HOST", "traefik."):
                    self.assertNotIn(key, self.snapshot[0])
                self.assertIn("ports:", self.template.read_text())

    def test_explicit_addresses_and_no_join_command_evaluation(self):
        self.state = dict(LocalNodeState="inactive", ControlAvailable=False)
        self.invoke("init-manager", "10.1.0.1", "10.2.0.1")
        self.assertEqual(self.cli.call_args_list[-2].args, ("swarm", "init", "--listen-addr", "10.1.0.1:2377",
                         "--advertise-addr", "10.1.0.1", "--data-path-addr", "10.2.0.1"))
        self.state["LocalNodeState"] = "inactive"
        self.invoke("init-worker", "docker swarm join --token SWMTKN-fixture host", reject=True)
        self.invoke("init-worker", "10.1.0.1:2377", "10.1.0.2", stdin="bad input\n", reject=True)
        self.invoke("init-worker", "10.1.0.1:2377", "10.1.0.2", stdin="SWMTKN-hidden-fixture\n")
        self.assertEqual(self.cli.call_args_list[-2].args[-3:], ("--token", "SWMTKN-hidden-fixture", "10.1.0.1:2377"))
        self.assertEqual(self.events, ["info --format", "swarm join", "info --format"])

    def test_cli_error_is_redacted(self):
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "", "sensitive fixture")):
            with self.assertRaises(swarm.Problem) as error:
                self.real_query("swarm", "join", "--token", "SWMTKN-hidden-fixture")
            self.assertNotIn("SWMTKN-", str(error.exception))
            self.assertNotIn("sensitive fixture", str(error.exception))

    @unittest.skipUnless(shutil.which("docker"), "Requires Docker CLI for offline stack config")
    def test_render_real_templates_without_daemon(self):
        self.real_render = True
        for path in sorted((swarm.HERE / "env-templates").glob("env.*.template")):
            config = re.sub(r"(?m)^([A-Z]+_VERSION)=$", r"\1=test", path.read_text())
            (self.root / ".env").write_text(config.replace("IAM_DATABASE=\n", "IAM_DATABASE=fixture\n"))
            self.invoke("check", self.template)
            self.assertFalse(self.snapshot[1].exists())
