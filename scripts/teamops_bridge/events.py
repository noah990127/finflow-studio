"""Normalized events. Keep raw provider data, auth headers and routing outside the boundary."""
from typing import Literal, NotRequired, TypedDict


class Meeting(TypedDict):
    externalId: str
    hostEmployeeId: str
    participantEmployeeIds: list[str]
    title: str
    transcript: str
    heldAt: str
    timeZone: str
    consent: Literal[True]
    unitId: NotRequired[str]
    projectId: NotRequired[str]
    agenda: NotRequired[str]
    calendarId: NotRequired[str]
    verifiedHostLines: NotRequired[list[int]]
    verifiedSpeakerLines: NotRequired[dict[str, list[int]]]


class CalendarEvent(TypedDict):
    externalId: str
    seriesId: NotRequired[str]
    organizerEmployeeId: str
    version: int
    cancelled: bool
    title: NotRequired[str]
    startsAt: NotRequired[str]
    endsAt: NotRequired[str]
    timeZone: NotRequired[str]


class Progress(TypedDict):
    eventId: str
    externalId: str
    employeeId: str
    projectKey: str
    sourceVersion: int
    version: int
    action: Literal["CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"]
    reason: NotRequired[str]
    note: NotRequired[str]
    progress: NotRequired[int]
    nextStep: NotRequired[str]
    eta: NotRequired[str]
    evidenceUrl: NotRequired[str]
    noEvidenceReason: NotRequired[str]
