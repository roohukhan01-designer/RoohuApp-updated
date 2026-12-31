"""Evidence-based multi-step task execution ledger tests."""

from ultron.server.task_execution import TaskExecution



def test_steps_are_recorded_in_execution_order():
    run = TaskExecution("open a page and save a file")
    first = run.record("desktop_click", {"name": "Open"}, "Clicked Open.")
    second = run.record("desktop_type", {"text": "hello"}, "Typed successfully.")
    assert [step.number for step in run.steps] == [1, 2]
    assert first.status == "verified"
    assert second.status == "verified"
    assert run.completion_allowed


def test_explicit_success_evidence_allows_completion():
    run = TaskExecution("save the document")
    run.record(
        "desktop_click",
        {"name": "Save"},
        "The document was saved successfully.",
    )
    assert run.completion_allowed
    assert not run.needs_attention


def test_failed_step_blocks_full_completion():
    run = TaskExecution("open and edit a file")
    run.record("open_app", {"name": "Editor"}, "Opened successfully.")
    run.record("desktop_type", {"text": "hello"}, "Tool failed: window not found.")
    assert [step.status for step in run.steps] == ["verified", "failed"]
    assert not run.completion_allowed
    assert "Do not say the whole task is complete" in run.instruction()


def test_no_change_is_unverified_not_success():
    run = TaskExecution("click the save button")
    run.record("desktop_click", {"name": "Save"}, "nothing on the page changed")
    assert run.steps[0].status == "unverified"
    assert not run.completion_allowed


def test_confirmation_is_pending_not_completed():
    run = TaskExecution("send the message")
    run.record(
        "send_message",
        {},
        "Prepared but NOT done yet; the user must confirm.",
    )
    assert run.steps[0].status == "pending"
    assert not run.completion_allowed


def test_generic_tool_reply_is_not_mistaken_for_success():
    run = TaskExecution("finish the task")
    run.record("desktop_click", {}, "ok")
    assert run.steps[0].status == "reported"
    assert not run.completion_allowed


def test_tool_result_text_is_bounded_and_arguments_are_copied():
    run = TaskExecution("task")
    args = {"text": "hello"}
    step = run.record("desktop_type", args, "x" * 2000)
    args["text"] = "changed"
    assert step.arguments == {"text": "hello"}
    assert len(step.result) == 1000


def test_read_only_tools_do_not_block_action_completion():
    run = TaskExecution("check the weather and open the browser")
    assert run.record("get_weather", {"location": "Islamabad"}, "Sunny.") is None
    assert run.record("desktop_elements", {}, "Read the current screen.") is None
    run.record("open_app", {"name": "Browser"}, "Opened successfully.")
    assert len(run.steps) == 1
    assert run.completion_allowed


def test_saved_but_unsent_draft_is_pending():
    run = TaskExecution("send the email")
    run.record(
        "draft_email",
        {},
        "Draft saved but NOT sent; waiting for confirmation.",
    )
    assert run.steps[0].status == "pending"
    assert not run.completion_allowed


def test_setting_and_media_success_messages_are_verified():
    run = TaskExecution("set volume and resume playback")
    run.record("set_volume", {"level": 40}, "Volume set to 40.")
    run.record("media_control", {"action": "resume"}, "Playback resumed.")
    assert [step.status for step in run.steps] == ["verified", "verified"]
    assert run.completion_allowed


def test_structured_success_is_verified_without_keyword_matching():
    run = TaskExecution("save the file")
    run.record("desktop_click", {}, '{"success": true, "message": "OK"}')
    assert run.steps[0].status == "verified"
    assert run.completion_allowed


def test_structured_failure_overrides_success_sounding_message():
    run = TaskExecution("save the file")
    run.record(
        "desktop_click",
        {},
        '{"success": false, "message": "Saved", "error": "permission denied"}',
    )
    assert run.steps[0].status == "failed"
    assert not run.completion_allowed


def test_structured_pending_and_no_change_are_not_success():
    run = TaskExecution("send the message")
    run.record("send_message", {}, '{"status": "requires_confirmation"}')
    run.record("desktop_click", {}, '{"success": true, "changed": false}')
    assert [step.status for step in run.steps] == ["pending", "unverified"]
    assert not run.completion_allowed


def test_multi_action_batch_is_reduced_to_one_observed_step():
    from ultron.server.task_execution import next_tool_batch

    calls = [
        {"id": "1", "function": {"name": "desktop_elements"}},
        {"id": "2", "function": {"name": "desktop_click"}},
    ]
    assert next_tool_batch(calls) == calls[:1]
