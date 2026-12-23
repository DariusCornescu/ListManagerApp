"""add match metric batches

Revision ID: ecb9c44ac096
Revises: f787337c7d90
Create Date: 2026-12-24 01:04:12.049414

"""
from alembic import op
import sqlalchemy as sa


revision = 'ecb9c44ac096'
down_revision = 'f787337c7d90'
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        'match_metric_batches',
        sa.Column('id', sa.Integer(), nullable=False),
        sa.Column('batch_id', sa.String(length=36), nullable=False),
        sa.Column('app_version', sa.String(length=50), nullable=True),
        sa.Column('auto_add', sa.Integer(), nullable=False),
        sa.Column('auto_add_undo', sa.Integer(), nullable=False),
        sa.Column('review_shown', sa.Integer(), nullable=False),
        sa.Column('review_selected_first', sa.Integer(), nullable=False),
        sa.Column('review_selected_second', sa.Integer(), nullable=False),
        sa.Column('review_selected_third', sa.Integer(), nullable=False),
        sa.Column('review_selected_other', sa.Integer(), nullable=False),
        sa.Column('review_dismissed', sa.Integer(), nullable=False),
        sa.Column('unknown_count', sa.Integer(), nullable=False),
        sa.Column('created_at', sa.DateTime(), nullable=False),
        sa.PrimaryKeyConstraint('id', name=op.f('pk_match_metric_batches'))
    )
    with op.batch_alter_table('match_metric_batches', schema=None) as batch_op:
        batch_op.create_index(batch_op.f('ix_match_metric_batches_batch_id'), ['batch_id'], unique=True)
        batch_op.create_index(batch_op.f('ix_match_metric_batches_created_at'), ['created_at'], unique=False)
        batch_op.create_index(batch_op.f('ix_match_metric_batches_id'), ['id'], unique=False)


def downgrade():
    with op.batch_alter_table('match_metric_batches', schema=None) as batch_op:
        batch_op.drop_index(batch_op.f('ix_match_metric_batches_id'))
        batch_op.drop_index(batch_op.f('ix_match_metric_batches_created_at'))
        batch_op.drop_index(batch_op.f('ix_match_metric_batches_batch_id'))

    op.drop_table('match_metric_batches')
