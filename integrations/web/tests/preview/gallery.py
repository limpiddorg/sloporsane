"""Export existing regression snapshots for the source-only screen gallery."""
import json
from .fixtures import sample_sessions


def examples():
    return [{
        'id': fixture.id, 'title': fixture.title, 'mode': fixture.mode,
        'status': fixture.status, 'messages': fixture.messages, 'info': fixture.info(),
        'implementation': fixture.implementation, 'versions': fixture.versions,
        'review': fixture.review, 'directories': fixture.directories,
    } for fixture in sample_sessions()]


if __name__ == '__main__':
    print(json.dumps(examples(), ensure_ascii=False))
