"""add alias suggestions

Revision ID: 3513a05d592a
Revises: ecb9c44ac096
Create Date: 2026-12-24 01:07:15.954690

"""
from alembic import op
import sqlalchemy as sa


revision = '3513a05d592a'
down_revision = 'ecb9c44ac096'
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        'alias_suggestions',
        sa.Column('id', sa.Integer(), nullable=False),
        sa.Column('product_id', sa.Integer(), nullable=False),
        sa.Column('phrase', sa.String(length=80), nullable=False),
        sa.Column('phrase_key', sa.String(length=80), nullable=False),
        sa.Column('status', sa.String(length=10), nullable=False),
        sa.Column('user_count', sa.Integer(), nullable=False),
        sa.Column('first_suggested_at', sa.DateTime(), nullable=False),
        sa.Column('last_suggested_at', sa.DateTime(), nullable=False),
        sa.ForeignKeyConstraint(['product_id'], ['products.id'], name=op.f('fk_alias_suggestions_product_id_products'), ondelete='CASCADE'),
        sa.PrimaryKeyConstraint('id', name=op.f('pk_alias_suggestions')),
        sa.UniqueConstraint('product_id', 'phrase_key', name='uq_alias_suggestions_product_id_phrase_key')
    )
    with op.batch_alter_table('alias_suggestions', schema=None) as batch_op:
        batch_op.create_index(batch_op.f('ix_alias_suggestions_id'), ['id'], unique=False)
        batch_op.create_index(batch_op.f('ix_alias_suggestions_status'), ['status'], unique=False)

    op.create_table(
        'alias_suggestion_users',
        sa.Column('suggestion_id', sa.Integer(), nullable=False),
        sa.Column('user_id', sa.Integer(), nullable=False),
        sa.ForeignKeyConstraint(['suggestion_id'], ['alias_suggestions.id'], name=op.f('fk_alias_suggestion_users_suggestion_id_alias_suggestions'), ondelete='CASCADE'),
        sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_alias_suggestion_users_user_id_users'), ondelete='CASCADE'),
        sa.PrimaryKeyConstraint('suggestion_id', 'user_id', name=op.f('pk_alias_suggestion_users'))
    )
    with op.batch_alter_table('alias_suggestion_users', schema=None) as batch_op:
        batch_op.create_index(batch_op.f('ix_alias_suggestion_users_user_id'), ['user_id'], unique=False)


def downgrade():
    with op.batch_alter_table('alias_suggestion_users', schema=None) as batch_op:
        batch_op.drop_index(batch_op.f('ix_alias_suggestion_users_user_id'))

    op.drop_table('alias_suggestion_users')
    with op.batch_alter_table('alias_suggestions', schema=None) as batch_op:
        batch_op.drop_index(batch_op.f('ix_alias_suggestions_status'))
        batch_op.drop_index(batch_op.f('ix_alias_suggestions_id'))

    op.drop_table('alias_suggestions')
